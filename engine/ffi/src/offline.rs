use super::{BridgeError, EngineStorage, storage_lock_error};
use wasmdroid_engine::{
    offline,
    registry::wasmer::WasmerRegistry,
    state::ApplicationTarget,
    store::{ContentStore, InstallBudget},
};

fn parse_target(json: &str) -> Result<ApplicationTarget, BridgeError> {
    if json.len() > 4096 {
        return Err(BridgeError::Operation {
            reason: "Application target exceeds input limit".into(),
        });
    }
    Ok(serde_json::from_str(json)?)
}

#[uniffi::export]
impl EngineStorage {
    pub fn verify_offline_availability(&self, target_json: String) -> Result<String, BridgeError> {
        let target = parse_target(&target_json)?;
        let session = self
            .session
            .lock()
            .map_err(|_| storage_lock_error())?
            .connection()?;
        let store = ContentStore::open(session.root().join("store"))?;
        Ok(serde_json::to_string(&offline::verify(
            session.state(),
            &store,
            &target,
        )?)?)
    }
    pub fn repair_offline_availability(
        &self,
        target_json: String,
        reviewed_json: String,
        max_new_bytes: u64,
        max_store_bytes: Option<u64>,
    ) -> Result<String, BridgeError> {
        if reviewed_json.len() > 2 * 1024 * 1024 {
            return Err(BridgeError::Operation {
                reason: "Offline verification report exceeds limit".into(),
            });
        }
        let reviewed: Vec<offline::OfflineFile> = serde_json::from_str(&reviewed_json)?;
        let target = parse_target(&target_json)?;
        let session = self
            .session
            .lock()
            .map_err(|_| storage_lock_error())?
            .connection()?;
        let store = ContentStore::open(session.root().join("store"))?;
        let registry = WasmerRegistry::new()?;
        Ok(serde_json::to_string(&offline::repair(
            session.state(),
            &store,
            &target,
            &registry,
            |image| registry.resolve_pinned(image),
            InstallBudget {
                max_new_bytes,
                max_store_bytes,
            },
            &reviewed,
        )?)?)
    }
}
