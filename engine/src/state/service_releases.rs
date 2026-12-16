//! Stopped, standalone release changes. The previous package remains installed
//! until another switch or removal. Dataset bytes are never rolled back here.
use super::lifecycle::{event, kind_name};
use super::*;
use crate::{
    api::{ArtifactKind, ArtifactReference, InstanceState, MountSource, RestartPolicy},
    registry::Registry,
    store::{ContentStore, Digest},
};
use semver::Version;
use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize, Clone, PartialEq, Eq, Debug)]
#[serde(deny_unknown_fields)]
pub struct ReleasePin {
    pub reference: ArtifactReference,
    pub digest: Digest,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ReleaseSwitch {
    pub identity: String,
    pub version: u64,
    pub current: ReleasePin,
    pub target: ReleasePin,
    pub rollback: bool,
}

fn version(reference: &ArtifactReference) -> Result<(&str, Version)> {
    let invalid =
        || EngineError::Unsupported("an exact Wasmer registry release is required".into());
    let (path, number) = reference.as_str().rsplit_once('@').ok_or_else(invalid)?;
    let name = path.strip_prefix("wasmer.io/").ok_or_else(invalid)?;
    if name.contains(['@', ':']) || name.split('/').count() != 2 {
        return Err(invalid());
    }
    Ok((path, Version::parse(number).map_err(|_| invalid())?))
}

fn newer(current: &ArtifactReference, candidate: &ArtifactReference) -> Result<bool> {
    let (package, old) = version(current)?;
    let (other, new) = version(candidate)?;
    if package != other {
        return Err(EngineError::Invalid("package name changed".into()));
    }
    Ok(new.pre.is_empty() && new.cmp_precedence(&old).is_gt())
}

/// Resolve the registry's default release without using the text search index
/// or retaining its temporary URL. Do not silently opt into prereleases.
pub fn latest_service_release(
    registry: &dyn Registry,
    current: &ArtifactReference,
) -> Result<Option<ReleasePin>> {
    let (package, _) = version(current)?;
    let image = registry
        .resolve(&ArtifactReference::parse(package)?)?
        .artifact;
    Ok(newer(current, &image.reference)?.then_some(ReleasePin {
        reference: image.reference,
        digest: image.digest,
    }))
}

impl StateDb {
    pub fn previous_release(&self, id: &str) -> Result<Option<ReleasePin>> {
        let row: Option<(String, String)> = self
            .connection
            .query_row(
                "SELECT reference,digest FROM service_rollback WHERE profile_id=?1",
                [self.browser_identity(id)?],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        row.map(|(reference, digest)| {
            Ok(ReleasePin {
                reference: ArtifactReference::parse(reference)?,
                digest: Digest::parse(digest)?,
            })
        })
        .transpose()
    }

    /// The common actor must fence jobs and data ownership. No caller-supplied
    /// configuration can be smuggled into this operation. The release change
    /// also retires the old website and shortcut identity.
    pub fn switch_service_release(
        &self,
        store: &ContentStore,
        id: &str,
        request: &ReleaseSwitch,
    ) -> Result<u64> {
        let conflict = || EngineError::Conflict("release review changed".into());
        let upgrading = newer(&request.current.reference, &request.target.reference)?;
        if !request.rollback && !upgrading {
            return Err(EngineError::Invalid(
                "expected a newer stable release".into(),
            ));
        }
        let _lease = store.installation_lease()?;
        let image = self.artifact(&request.target.reference)?;
        if image.digest != request.target.digest || image.kind != ArtifactKind::Webc {
            return Err(conflict());
        }
        // Keep hashing out of the SQLite write transaction and the owner actor.
        crate::offline::verify_release(self, store, image.clone())?;

        let tx = self.connection.unchecked_transaction()?;
        let old = self.instance(id)?;
        if old.version != request.version
            || self.browser_identity(id)? != request.identity
            || old.spec.artifact_ref != request.current.reference
            || self.artifact(&old.spec.artifact_ref)?.digest != request.current.digest
            || old.spec.artifact_ref == image.reference
            || serde_json::to_value(self.artifact(&image.reference)?)?
                != serde_json::to_value(&image)?
            || (request.rollback && self.previous_release(id)?.as_ref() != Some(&request.target))
        {
            return Err(conflict());
        }
        if old.kind != image.kind
            || image.driver != old.driver
            || old.driver != "wasmer-local"
            || old.spec.endpoint_id != "local"
            || self.stack_for_instance(id)?.is_some()
            || !matches!(
                old.state,
                InstanceState::Created | InstanceState::Exited | InstanceState::Dead
            )
            || !image.commands.contains(&old.spec.command)
        {
            return Err(EngineError::Unsupported(
                "stop an individual app with a matching installed command first".into(),
            ));
        }
        let mut spec = old.spec;
        spec.artifact_ref = image.reference.clone();
        crate::stacks::validate_worker_artifact_pin(&spec, &image)?;
        spec.internet_access = false;
        spec.lan_access = false;
        spec.start_on_boot = false;
        spec.restart_policy = RestartPolicy::No;
        for binding in &mut spec.ports {
            binding.host_port = 0;
        }
        let pending = self.volume_deletions()?;
        for mount in &spec.mounts {
            let MountSource::Volume(name) = &mount.source else {
                return Err(EngineError::Unsupported(
                    "only named volumes can be retained".into(),
                ));
            };
            self.volume(name)?;
            if pending.contains(name) {
                return Err(conflict());
            }
        }
        spec.validate()?;
        image.check_command_runner(&spec)?;
        let serialized = serde_json::to_string(&spec)?;
        if serialized.len() > 128 * 1024 {
            return Err(EngineError::Invalid(
                "service specification exceeds limit".into(),
            ));
        }
        self.clear_run_intent_for_edit(&tx, id)?;
        let expected = i64::try_from(old.version).map_err(|_| conflict())?;
        let next = expected.checked_add(1).ok_or_else(conflict)?;
        if tx.execute("UPDATE instances SET artifact_ref=?1, spec_json=?2, version=?3 WHERE id=?4 AND version=?5",
                      params![image.reference.as_str(), serialized, next, id, expected])? != 1 {
            return Err(conflict());
        }
        tx.execute(
            "DELETE FROM instance_browser_identity WHERE instance_id=?1",
            [id],
        )?;
        event(
            &tx,
            Some(id),
            kind_name(old.kind),
            &old.driver,
            serde_json::json!({
                "type":"service_release_changed", "version":next, "rollback":request.rollback,
            }),
        )?;
        self.allocate_browser_identity(&tx, id, self.connection.last_insert_rowid())?;
        tx.execute(
            "INSERT INTO service_rollback(profile_id,reference,digest) VALUES (?1,?2,?3)",
            params![
                self.browser_identity(id)?,
                request.current.reference.as_str(),
                request.current.digest.as_str()
            ],
        )?;
        tx.commit()?;
        Ok(next as u64)
    }
}
