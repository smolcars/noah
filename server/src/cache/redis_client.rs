use anyhow::Context;
use deadpool_redis::{
    Connection, Pool, PoolConfig, Runtime,
    redis::{AsyncCommands, FromRedisValue, Script, ToSingleRedisArg, cmd, pipe},
};

use super::keyspace::RedisKey;

/// Redis connection pool. Every command takes a `RedisKey`, never a string.
#[derive(Clone)]
pub struct RedisClient {
    pool: Pool,
}

impl RedisClient {
    pub fn new(connection_url: &str) -> anyhow::Result<Self> {
        Self::with_pool_size(connection_url, 32)
    }

    pub fn with_pool_size(connection_url: &str, max_size: usize) -> anyhow::Result<Self> {
        let mut config = deadpool_redis::Config::from_url(connection_url);
        config.pool = Some(PoolConfig {
            max_size,
            ..Default::default()
        });
        let pool = config
            .create_pool(Some(Runtime::Tokio1))
            .context("Failed to create Redis pool")?;

        Ok(Self { pool })
    }

    async fn connection(&self) -> anyhow::Result<Connection> {
        self.pool
            .get()
            .await
            .context("Failed to acquire Redis connection")
    }

    pub async fn check_connection(&self) -> anyhow::Result<()> {
        let mut connection = self.connection().await?;
        let _: String = cmd("PING")
            .query_async(&mut connection)
            .await
            .context("Failed to connect to Redis")?;
        Ok(())
    }

    pub async fn get<V: FromRedisValue>(&self, key: &RedisKey) -> anyhow::Result<V> {
        Ok(self.connection().await?.get(key.as_str()).await?)
    }

    pub async fn get_del<V: FromRedisValue>(&self, key: &RedisKey) -> anyhow::Result<V> {
        Ok(self.connection().await?.get_del(key.as_str()).await?)
    }

    pub async fn set<V: ToSingleRedisArg + Send + Sync>(
        &self,
        key: &RedisKey,
        value: V,
    ) -> anyhow::Result<()> {
        Ok(self.connection().await?.set(key.as_str(), value).await?)
    }

    pub async fn set_ex<V: ToSingleRedisArg + Send + Sync>(
        &self,
        key: &RedisKey,
        value: V,
        ttl_seconds: u64,
    ) -> anyhow::Result<()> {
        Ok(self
            .connection()
            .await?
            .set_ex(key.as_str(), value, ttl_seconds)
            .await?)
    }

    /// Sets every key in one MULTI/EXEC, so no reader sees some keys from one call and some from
    /// another.
    pub async fn set_ex_all(
        &self,
        entries: &[(&RedisKey, &str)],
        ttl_seconds: u64,
    ) -> anyhow::Result<()> {
        let mut pipeline = pipe();
        pipeline.atomic();
        for (key, value) in entries {
            pipeline.set_ex(key.as_str(), *value, ttl_seconds).ignore();
        }
        Ok(pipeline.query_async(&mut self.connection().await?).await?)
    }

    /// Gets every key in one MULTI/EXEC, so all values come from the same moment.
    pub async fn get_all<V: FromRedisValue>(&self, keys: &[&RedisKey]) -> anyhow::Result<V> {
        let mut pipeline = pipe();
        pipeline.atomic();
        for key in keys {
            pipeline.get(key.as_str());
        }
        Ok(pipeline.query_async(&mut self.connection().await?).await?)
    }

    pub async fn incr<V: ToSingleRedisArg + FromRedisValue + Send + Sync>(
        &self,
        key: &RedisKey,
        delta: V,
    ) -> anyhow::Result<V> {
        Ok(self.connection().await?.incr(key.as_str(), delta).await?)
    }

    pub async fn del(&self, key: &RedisKey) -> anyhow::Result<()> {
        Ok(self.connection().await?.del(key.as_str()).await?)
    }

    /// Runs a Lua script atomically. Dragonfly runs a script only on the keys it declares, so
    /// every key the script touches must be in `keys`.
    pub async fn run_script<V: FromRedisValue>(
        &self,
        script: &Script,
        keys: &[&RedisKey],
        args: &[String],
    ) -> anyhow::Result<V> {
        let mut invocation = script.prepare_invoke();
        for key in keys {
            invocation.key(key.as_str());
        }
        invocation.arg(args);
        Ok(invocation
            .invoke_async(&mut self.connection().await?)
            .await?)
    }

    /// The same fields of every hash, in one pipeline. A missing field, or any field of a missing
    /// hash, is `None`.
    pub async fn hmget_each(
        &self,
        keys: &[RedisKey],
        fields: &[&str],
    ) -> anyhow::Result<Vec<Vec<Option<String>>>> {
        if keys.is_empty() {
            return Ok(Vec::new());
        }
        let mut pipeline = pipe();
        for key in keys {
            pipeline.cmd("HMGET").arg(key.as_str()).arg(fields);
        }
        Ok(pipeline.query_async(&mut self.connection().await?).await?)
    }

    /// Members scored from `min` (exclusive) to `max` (inclusive), highest first: at most `limit`,
    /// or all of them.
    pub async fn zrevrangebyscore(
        &self,
        key: &RedisKey,
        max: i64,
        min_exclusive: i64,
        limit: Option<usize>,
    ) -> anyhow::Result<Vec<String>> {
        // A negative count is no limit.
        let count = limit.map_or(Ok(-1), isize::try_from)?;
        Ok(self
            .connection()
            .await?
            .zrevrangebyscore_limit(key.as_str(), max, format!("({min_exclusive}"), 0, count)
            .await?)
    }

    /// Members scored `min` or more, lowest first.
    pub async fn zrangebyscore_from(
        &self,
        key: &RedisKey,
        min: i64,
    ) -> anyhow::Result<Vec<String>> {
        Ok(self
            .connection()
            .await?
            .zrangebyscore(key.as_str(), min, "+inf")
            .await?)
    }

    /// How many members score above `min`.
    pub async fn zcount_above(&self, key: &RedisKey, min_exclusive: i64) -> anyhow::Result<usize> {
        Ok(self
            .connection()
            .await?
            .zcount(key.as_str(), format!("({min_exclusive}"), "+inf")
            .await?)
    }

    pub async fn smembers(&self, key: &RedisKey) -> anyhow::Result<Vec<String>> {
        Ok(self.connection().await?.smembers(key.as_str()).await?)
    }

    #[cfg(test)]
    pub async fn exists(&self, key: &RedisKey) -> anyhow::Result<bool> {
        Ok(self.connection().await?.exists(key.as_str()).await?)
    }

    /// Deletes only keys in this server's `keyspace::NAMESPACES` so test resets never touch
    /// unrelated keys that may exist in the same Redis logical database.
    #[cfg(test)]
    pub async fn clear_server_keys(&self) -> anyhow::Result<()> {
        let mut conn = self.connection().await?;
        for prefix in super::keyspace::TEST_NAMESPACES {
            let pattern = format!("{prefix}*");
            let mut cursor: u64 = 0;
            loop {
                let (next_cursor, keys): (u64, Vec<String>) = cmd("SCAN")
                    .arg(cursor)
                    .arg("MATCH")
                    .arg(&pattern)
                    .arg("COUNT")
                    .arg(256)
                    .query_async(&mut conn)
                    .await?;
                if !keys.is_empty() {
                    let _: usize = cmd("DEL").arg(&keys).query_async(&mut conn).await?;
                }
                cursor = next_cursor;
                if cursor == 0 {
                    break;
                }
            }
        }
        Ok(())
    }

    /// Raw access for tests that play another writer, such as an older server or an attacker.
    #[cfg(test)]
    pub async fn raw_connection(&self) -> anyhow::Result<Connection> {
        self.connection().await
    }
}
