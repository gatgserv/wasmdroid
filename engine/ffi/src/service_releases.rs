//! A release action requires the reviewed service incarnation, revision and installed digest.
use super::{BridgeError, EngineStorage, storage_lock_error};
use wasmdroid_engine::{
    api::ArtifactReference,
    registry::wasmer::WasmerRegistry,
    state::{ReleaseSwitch, latest_service_release},
    store::ContentStore,
};

#[uniffi::export]
impl EngineStorage {
    pub fn latest_service_release(&self, reference: String) -> Result<String, BridgeError> {
        if reference.len() > 1024 {
            return Err(BridgeError::Operation {
                reason: "Release name exceeds limit".into(),
            });
        }
        Ok(serde_json::to_string(&latest_service_release(
            &WasmerRegistry::new()?,
            &ArtifactReference::parse(reference)?,
        )?)?)
    }

    pub fn previous_release(&self, id: String) -> Result<String, BridgeError> {
        let session = self.session.lock().map_err(|_| storage_lock_error())?;
        Ok(serde_json::to_string(
            &session.state().previous_release(&id)?,
        )?)
    }

    pub fn switch_service_release(&self, id: String, request: String) -> Result<u64, BridgeError> {
        if request.len() > 8192 {
            return Err(BridgeError::Operation {
                reason: "Release review exceeds limit".into(),
            });
        }
        let request: ReleaseSwitch =
            serde_json::from_str(&request).map_err(|_| BridgeError::Operation {
                reason: "Invalid release review".into(),
            })?;
        let session = self
            .session
            .lock()
            .map_err(|_| storage_lock_error())?
            .connection_handle()
            .connect()?;
        let store = ContentStore::open(session.root().join("store"))?;
        Ok(session
            .state()
            .switch_service_release(&store, &id, &request)?)
    }
}
