use bitcoin::hashes::{Hash, sha256};

use super::{keyspace::RedisKey, redis_client::RedisClient};

const INVOICE_TTL_SECONDS: u64 = 60;
// Keep the URL usable for reconciliation after the invoice itself expires.
const VERIFY_TTL_SECONDS: u64 = 24 * 60 * 60;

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

    /// Only the callback gets the token. Redis holds its hash and the exact barkd invoice.
    pub async fn issue_verification(&self, invoice: &str) -> anyhow::Result<String> {
        let token = hex::encode(rand::random::<[u8; 32]>());
        self.client
            .set_ex(&verify_key(&token), invoice, VERIFY_TTL_SECONDS)
            .await?;
        Ok(token)
    }

    pub async fn verification_invoice(&self, token: &str) -> anyhow::Result<Option<String>> {
        self.client.get(&verify_key(token)).await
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
