use super::{BridgeError, EngineStorage, storage_lock_error};
use wasmdroid_engine::EngineError;

#[uniffi::export]
impl EngineStorage {
    pub fn edit_volume_file(
        &self,
        volume: String,
        path: String,
        request: String,
    ) -> Result<String, BridgeError> {
        let session = self
            .session
            .lock()
            .map_err(|_| storage_lock_error())?
            .connection_handle()
            .connect()?;
        Ok(wasmdroid_engine::data_tools::apply(
            &session, &volume, &path, &request,
        )?)
    }

    pub fn create_project(
        &self,
        id: String,
        spec: String,
        digest: String,
    ) -> Result<String, BridgeError> {
        self.validate_service_spec(spec.clone())?;
        let spec = serde_json::from_str(&spec)
            .map_err(|_| EngineError::Invalid("invalid project settings".into()))?;
        let digest = wasmdroid_engine::store::Digest::parse(digest)?;
        let session = self.session.lock().map_err(|_| storage_lock_error())?;
        Ok(serde_json::to_string(
            &session.state().create_project(&id, &spec, &digest)?,
        )?)
    }
}
