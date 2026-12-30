use bitcoin::hashes::{Hash, sha256};
use serde::{Deserialize, Serialize};

use super::{keyspace::RedisKey, redis_client::RedisClient};

const INVOICE_TTL_SECONDS: u64 = 60;
// Keep the URL usable for reconciliation after the invoice itself expires.
const VERIFY_TTL_SECONDS: u64 = 24 * 60 * 60;

/// The callback fixes which source can confirm settlement, even if barkd later becomes available.
#[derive(Serialize, Deserialize)]
pub enum VerificationSource {
    Barkd,
    Device,
    ReportedArk,
}

fn verify_key(token: &str) -> RedisKey {
    RedisKey::lnurl_verify(&sha256::Hash::hash(token.as_bytes()).to_string())
}

#[derive(Clone)]
pub struct InvoiceStore {
    client: RedisClient,
}

impl InvoiceStore {
    pub fn new(client: RedisClient) -> Self {
        Self { client }
    }

    /// Redis maps the token hash to the exact invoice or the ID of a reported Ark receive.
    pub async fn issue_verification(
        &self,
        source: VerificationSource,
        target: &str,
    ) -> anyhow::Result<String> {
        let token = hex::encode(rand::random::<[u8; 32]>());
        let record = serde_json::to_string(&(source, target))?;
        self.client
            .set_ex(&verify_key(&token), record, VERIFY_TTL_SECONDS)
            .await?;
        Ok(token)
    }

    pub async fn verification_target(
        &self,
        token: &str,
    ) -> anyhow::Result<Option<(VerificationSource, String)>> {
        let record: Option<String> = self.client.get(&verify_key(token)).await?;
        Ok(record.as_deref().map(serde_json::from_str).transpose()?)
    }

    pub async fn store(
        &self,
        pubkey: &str,
        transaction_id: &str,
        invoice: &str,
    ) -> anyhow::Result<()> {
        let key = RedisKey::lnurl_invoice(pubkey, transaction_id);
        self.client.set_ex(&key, invoice, INVOICE_TTL_SECONDS).await
    }

    pub async fn get(&self, pubkey: &str, transaction_id: &str) -> anyhow::Result<Option<String>> {
        self.client
            .get(&RedisKey::lnurl_invoice(pubkey, transaction_id))
            .await
    }

    pub async fn remove(&self, pubkey: &str, transaction_id: &str) -> anyhow::Result<()> {
        self.client
            .del(&RedisKey::lnurl_invoice(pubkey, transaction_id))
            .await
    }
}
