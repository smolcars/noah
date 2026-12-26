use crate::{
    AppState,
    db::{
        job_status_repo::JobStatusRepository,
        notification_tracking_repo::NotificationTrackingRepository,
    },
    push::{NOTIFICATION_CONCURRENCY_LIMIT, PushDispatchReceipt, send_unique_k1_notifications},
    types::{NotificationRequestData, ReportStatus},
};
use std::{
    future::{Future, ready},
    sync::atomic::{AtomicBool, Ordering},
};

use anyhow::Result;
use chrono::Utc;
use expo_push_notification_client::{Expo, ExpoClientOptions, Priority};
use futures_util::{StreamExt, TryFutureExt, stream};
use tracing::{debug, info, warn};

/// Runs `job` for several users at once. The first error keeps further users from starting, lets
/// those under way finish so none is left half done, and is returned.
pub async fn for_each_user<T, F: Future<Output = Result<T>>>(
    users: Vec<String>,
    job: impl Fn(String) -> F,
) -> Result<Vec<T>> {
    let failed = AtomicBool::new(false);
    stream::iter(users)
        .take_while(|_| ready(!failed.load(Ordering::Relaxed)))
        .map(|user| job(user).inspect_err(|_| failed.store(true, Ordering::Relaxed)))
        .buffer_unordered(NOTIFICATION_CONCURRENCY_LIMIT)
        .collect::<Vec<_>>()
        .await
        .into_iter()
        .collect()
}

#[derive(Debug, Clone)]
pub struct NotificationRequest {
    pub priority: Priority,
    pub data: NotificationRequestData,
    pub target_pubkey: Option<String>, // None means broadcast to all users
}

pub struct NotificationCoordinator {
    app_state: AppState,
    pub(crate) expo: Expo,
    min_spacing_minutes: i64,
}

impl NotificationCoordinator {
    pub fn new(app_state: AppState) -> Self {
        let min_spacing_minutes = app_state.config.notification_spacing_minutes;
        let expo = Expo::new(ExpoClientOptions {
            access_token: Some(app_state.config.expo_access_token.clone()),
        });
        Self {
            app_state,
            expo,
            min_spacing_minutes,
        }
    }

    /// Send a notification with coordination and spacing rules
    pub async fn send_notification(&self, request: NotificationRequest) -> Result<()> {
        let tracking_repo = NotificationTrackingRepository::new(&self.app_state.db_pool);

        match request.target_pubkey {
            Some(ref pubkey) => {
                self.send_to_user(pubkey, &request, &tracking_repo).await?;
            }
            None => {
                self.broadcast_notification(&request, &tracking_repo)
                    .await?;
            }
        }

        Ok(())
    }

    /// Send a notification to a specific user with coordination checks
    async fn send_to_user(
        &self,
        pubkey: &str,
        request: &NotificationRequest,
        tracking_repo: &NotificationTrackingRepository<'_>,
    ) -> Result<()> {
        // Check if user should receive this notification
        if !self
            .should_send_to_user(pubkey, request, tracking_repo)
            .await?
        {
            debug!(
                "Skipping {} notification to {} due to coordination rules",
                request.data.notification_type(),
                pubkey
            );
            return Ok(());
        }

        if self.dispatch_to_user(pubkey, request).await? {
            info!(
                "Sent {} notification to {}",
                request.data.notification_type(),
                pubkey
            );
        }

        Ok(())
    }

    /// Sends without coordination checks and records the pending job report. Returns whether
    /// the notification went out.
    async fn dispatch_to_user(&self, pubkey: &str, request: &NotificationRequest) -> Result<bool> {
        let dispatches = send_unique_k1_notifications(
            self.expo.clone(),
            self.app_state.clone(),
            request.data.clone(),
            Some(pubkey.to_string()),
        )
        .await?;

        // The push module logs why: no push token, or the send failed.
        if dispatches.is_empty() {
            debug!(
                "No {} notification dispatched to {}",
                request.data.notification_type(),
                pubkey
            );
            return Ok(false);
        }

        self.record_pending_job_reports(&request.data, &dispatches)
            .await?;

        Ok(true)
    }

    /// Broadcast a notification to all eligible users
    async fn broadcast_notification(
        &self,
        request: &NotificationRequest,
        tracking_repo: &NotificationTrackingRepository<'_>,
    ) -> Result<()> {
        let eligible_users = if request.priority == Priority::High {
            // `Priority::High` is used for critical notifications that go to all users
            self.get_all_users().await?
        } else {
            // Normal notifications respect spacing
            tracking_repo
                .get_eligible_users(self.min_spacing_minutes)
                .await?
        };

        if eligible_users.is_empty() {
            debug!(
                "No eligible users for {} notification",
                request.data.notification_type()
            );
            return Ok(());
        }

        info!(
            "Broadcasting {} notification to {} users",
            request.data.notification_type(),
            eligible_users.len()
        );

        // High priority skips the spacing rules, and get_eligible_users() already applied them to
        // everyone else, so each user is sent to without another check. A refused send isn't an
        // error here; only a failing database is, and that would fail for the rest too.
        let sent = for_each_user(eligible_users, |pubkey| async move {
            self.dispatch_to_user(&pubkey, request).await
        })
        .await?;

        info!(
            "Broadcast complete for {}: sent={}",
            request.data.notification_type(),
            sent.into_iter().filter(|sent| *sent).count()
        );

        Ok(())
    }

    /// Determine if a notification should be sent to a specific user
    async fn should_send_to_user(
        &self,
        pubkey: &str,
        request: &NotificationRequest,
        tracking_repo: &NotificationTrackingRepository<'_>,
    ) -> Result<bool> {
        // `Priority::High` notifications bypass spacing checks
        if request.priority == Priority::High {
            return Ok(true);
        }

        // For normal priority, check spacing
        let can_send = tracking_repo
            .can_send_notification(pubkey, self.min_spacing_minutes)
            .await?;

        if !can_send
            && let Some(last_time) = tracking_repo.get_last_notification_time(pubkey).await?
        {
            let minutes_since = (Utc::now() - last_time).num_minutes();
            debug!(
                "Spacing check failed for {}: last notification {} minutes ago (need {})",
                pubkey, minutes_since, self.min_spacing_minutes
            );
        }

        Ok(can_send)
    }

    async fn record_pending_job_reports(
        &self,
        notification_data: &NotificationRequestData,
        dispatches: &[PushDispatchReceipt],
    ) -> Result<()> {
        let Some(report_type) = notification_data.report_type() else {
            return Ok(());
        };

        for dispatch in dispatches {
            if dispatch.notification_k1.is_empty() {
                warn!(
                    "Missing notification k1 for dispatched {} notification to {}",
                    notification_data.notification_type(),
                    dispatch.pubkey
                );
                continue;
            }

            let mut tx = self.app_state.db_pool.begin().await?;
            JobStatusRepository::create_with_k1_and_prune(
                &mut tx,
                &dispatch.pubkey,
                &dispatch.notification_k1,
                &report_type,
                &ReportStatus::Pending,
                None,
            )
            .await?;
            tx.commit().await?;
        }

        Ok(())
    }

    /// Get all users from the database
    async fn get_all_users(&self) -> Result<Vec<String>> {
        let pubkeys = sqlx::query_scalar::<_, String>("SELECT pubkey FROM users")
            .fetch_all(&self.app_state.db_pool)
            .await?;

        Ok(pubkeys)
    }
}

#[cfg(test)]
mod tests {
    use std::{sync::atomic::AtomicUsize, time::Duration};

    use super::*;

    #[tokio::test]
    async fn an_error_stops_new_users_but_not_those_under_way() {
        let (started, finished) = (AtomicUsize::new(0), AtomicUsize::new(0));
        let users = (0..NOTIFICATION_CONCURRENCY_LIMIT * 3).map(|user| user.to_string());

        let result = for_each_user(users.collect(), |user| {
            let (started, finished) = (&started, &finished);
            async move {
                started.fetch_add(1, Ordering::Relaxed);
                tokio::task::yield_now().await;
                anyhow::ensure!(user != "3", "database is down");
                tokio::time::sleep(Duration::from_millis(5)).await;
                finished.fetch_add(1, Ordering::Relaxed);
                Ok(())
            }
        })
        .await;

        assert_eq!(result.unwrap_err().to_string(), "database is down");
        assert_eq!(started.into_inner(), NOTIFICATION_CONCURRENCY_LIMIT);
        assert_eq!(finished.into_inner(), NOTIFICATION_CONCURRENCY_LIMIT - 1);
    }
}
