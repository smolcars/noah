use sqlx::{PgPool, postgres::PgConnection};

const TEST_SLOT_DB_OWNER_COMMENT: &str = "noah-server-test-slot";

pub enum SlotDbProvision {
    Owned,
    Foreign,
    Failed,
}

pub async fn try_advisory_lock(
    conn: &mut PgConnection,
    ns: i32,
    lock_id: i32,
) -> sqlx::Result<bool> {
    sqlx::query_scalar::<_, bool>("SELECT pg_try_advisory_lock($1, $2)")
        .bind(ns)
        .bind(lock_id)
        .fetch_one(conn)
        .await
}

pub async fn advisory_lock(conn: &mut PgConnection, ns: i32, lock_id: i32) -> sqlx::Result<()> {
    sqlx::query("SELECT pg_advisory_lock($1, $2)")
        .bind(ns)
        .bind(lock_id)
        .execute(conn)
        .await
        .map(|_| ())
}

pub async fn advisory_unlock(conn: &mut PgConnection, ns: i32, lock_id: i32) -> sqlx::Result<bool> {
    sqlx::query_scalar::<_, bool>("SELECT pg_advisory_unlock($1, $2)")
        .bind(ns)
        .bind(lock_id)
        .fetch_one(conn)
        .await
}

/// Creates a test slot database and tags it as owned by the test harness, or verifies that an
/// existing database with the same name carries the harness ownership comment.
pub async fn ensure_owned_slot_database(conn: &mut PgConnection, slot_db: &str) -> SlotDbProvision {
    assert!(
        !slot_db.is_empty()
            && slot_db
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-'),
        "Unexpected test slot database name: {slot_db}"
    );

    let create_sql = format!(r#"CREATE DATABASE "{slot_db}""#);
    match sqlx::query(sqlx::AssertSqlSafe(create_sql))
        .execute(&mut *conn)
        .await
    {
        Ok(_) => {
            let comment_sql =
                format!(r#"COMMENT ON DATABASE "{slot_db}" IS '{TEST_SLOT_DB_OWNER_COMMENT}'"#);
            if sqlx::query(sqlx::AssertSqlSafe(comment_sql))
                .execute(conn)
                .await
                .is_ok()
            {
                SlotDbProvision::Owned
            } else {
                SlotDbProvision::Foreign
            }
        }
        Err(sqlx::Error::Database(db_err)) if db_err.code().as_deref() == Some("42P04") => {
            // Only reuse an existing database if this test harness created and tagged it.
            let owner = sqlx::query_scalar::<_, Option<String>>(
                "SELECT shobj_description(oid, 'pg_database') FROM pg_database WHERE datname = $1",
            )
            .bind(slot_db)
            .fetch_optional(conn)
            .await
            .ok()
            .flatten()
            .flatten();
            if owner.as_deref() == Some(TEST_SLOT_DB_OWNER_COMMENT) {
                SlotDbProvision::Owned
            } else {
                SlotDbProvision::Foreign
            }
        }
        Err(_) => SlotDbProvision::Failed,
    }
}

pub async fn reset_test_tables(pool: &PgPool) -> sqlx::Result<()> {
    // Every other table references users(pubkey) ON DELETE CASCADE (directly or transitively).
    // DELETE avoids Postgres TRUNCATE's AccessExclusiveLock + relfilenode allocation overhead per test.
    sqlx::raw_sql(
        r#"
        DELETE FROM users;
        DELETE FROM fiat_rates;
        DELETE FROM daily_payment_counts;
        "#,
    )
    .execute(pool)
    .await
    .map(|_| ())
}

/// Makes a mailbox due for its next session.
pub async fn clear_mailbox_retry(pool: &PgPool, pubkey: &str) -> sqlx::Result<()> {
    sqlx::query("UPDATE mailbox_authorizations SET next_retry_at = NULL WHERE pubkey = $1")
        .bind(pubkey)
        .execute(pool)
        .await
        .map(|_| ())
}

/// A mailbox's failure count, and how many seconds after its last failure the retry is due.
pub async fn mailbox_retry_state(pool: &PgPool, pubkey: &str) -> sqlx::Result<(i32, f64)> {
    sqlx::query_as(
        "SELECT failure_count, EXTRACT(EPOCH FROM next_retry_at - updated_at)::float8
         FROM mailbox_authorizations WHERE pubkey = $1",
    )
    .bind(pubkey)
    .fetch_one(pool)
    .await
}
