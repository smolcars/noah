//! The payer data a matched LNURL-pay payment's push carries (docs/lnurl_pay.md).
//!
//! The app writes the notification text from it: on iOS a notification service extension, which
//! also runs after a force-quit. Like the notification text, it reaches the app through Apple,
//! Google or a UnifiedPush distributor as it is.

use serde::{Deserialize, Serialize};

use crate::types::LnurlPayReceivePayerData;

/// The `v` of the push field. Apps ignore a field with any other.
const VERSION: u8 = 2;

/// What the app shows.
#[derive(Serialize, Deserialize, Debug, Clone, PartialEq, Eq)]
pub struct LnurlPayReceiveNotification {
    /// What the recipient received, after barkd's fee.
    pub amount_sat: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub payer_data: Option<LnurlPayReceivePayerData>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub comment: Option<String>,
}

/// The `lnurl_pay_receive` object in a push's data: `v`, `amount_sat`, and `payer_data` and
/// `comment` when the payer sent them.
pub fn push_field(content: &LnurlPayReceiveNotification) -> serde_json::Value {
    let mut field = serde_json::json!({ "v": VERSION, "amount_sat": content.amount_sat });
    if let Some(payer_data) = &content.payer_data {
        field["payer_data"] = serde_json::json!(payer_data);
    }
    if let Some(comment) = &content.comment {
        field["comment"] = serde_json::json!(comment);
    }
    field
}

#[cfg(test)]
mod tests {
    use serde_json::{Value, json};

    use super::*;

    const FIXTURE: &str = "../apps/fixtures/lnurl-pay-receive-notification.json";

    #[derive(Serialize, Deserialize)]
    struct Fixture {
        cases: Vec<Case>,
    }

    #[derive(Serialize, Deserialize)]
    struct Case {
        name: String,
        /// The push's `lnurl_pay_receive` object.
        data: Value,
        /// What the app shows, or `None` when it must fall back to the push's own text.
        expected: Option<LnurlPayReceiveNotification>,
    }

    fn content(
        amount_sat: u64,
        name: Option<&str>,
        identifier: Option<&str>,
        comment: Option<&str>,
    ) -> LnurlPayReceiveNotification {
        LnurlPayReceiveNotification {
            amount_sat,
            payer_data: (name.is_some() || identifier.is_some()).then(|| {
                LnurlPayReceivePayerData {
                    name: name.map(str::to_string),
                    identifier: identifier.map(str::to_string),
                }
            }),
            comment: comment.map(str::to_string),
        }
    }

    /// The cases both apps read (apps/fixtures). `UPDATE_FIXTURES=1` rewrites the file.
    fn fixture() -> Fixture {
        let valid = [
            (
                "payer data and comment",
                content(
                    9_880,
                    Some("Alice Payer"),
                    Some("alice@example.com"),
                    Some("Thanks for the coffee"),
                ),
            ),
            ("name only", content(21, Some("Zoë"), None, None)),
            (
                "identifier only",
                content(2_500, None, Some("bob@example.com"), None),
            ),
            (
                "comment only",
                content(1_000, None, None, Some("From the meetup")),
            ),
            ("no payer data or comment", content(330, None, None, None)),
            (
                "unicode and emoji",
                content(
                    42_000,
                    Some("李雷 🚀"),
                    None,
                    Some("Merci pour le café ☕ — à bientôt 👋🏽"),
                ),
            ),
        ];
        let invalid = [
            (
                "an unknown version",
                json!({"v": 3, "amount_sat": 1000, "comment": "Hi"}),
            ),
            (
                "the sealed version 1",
                json!({"v": 1, "id": "0b7f3e0c-3c1a-4a59-9d55-5d0c2a1e7f01", "sealed": "AQEB"}),
            ),
            ("no version", json!({"amount_sat": 1000})),
            ("no amount", json!({"v": 2, "comment": "Hi"})),
            ("amount as a string", json!({"v": 2, "amount_sat": "1000"})),
            ("negative amount", json!({"v": 2, "amount_sat": -1})),
            (
                "payer data not an object",
                json!({"v": 2, "amount_sat": 1000, "payer_data": "Alice"}),
            ),
        ];
        Fixture {
            cases: valid
                .into_iter()
                .map(|(name, content)| Case {
                    name: name.to_string(),
                    data: push_field(&content),
                    expected: Some(content),
                })
                .chain(invalid.into_iter().map(|(name, data)| Case {
                    name: name.to_string(),
                    data,
                    expected: None,
                }))
                .collect(),
        }
    }

    /// The rule the apps follow: this version, a whole number of sats, and payer data and a
    /// comment of the right types when present.
    fn read(data: &Value) -> Option<LnurlPayReceiveNotification> {
        if *data.get("v")? != VERSION {
            return None;
        }
        serde_json::from_value(data.clone()).ok()
    }

    #[test]
    fn fixture_matches_what_the_server_sends() {
        let expected = serde_json::to_string_pretty(&fixture()).unwrap() + "\n";
        if std::env::var("UPDATE_FIXTURES").is_ok() {
            std::fs::write(FIXTURE, &expected).unwrap();
        }
        let stored = std::fs::read_to_string(FIXTURE)
            .unwrap()
            .replace("\r\n", "\n");
        assert_eq!(
            stored, expected,
            "{FIXTURE} is stale; run UPDATE_FIXTURES=1 cargo test -p server lnurl_pay_notification"
        );
    }

    #[test]
    fn every_case_reads_as_expected() {
        for case in fixture().cases {
            assert_eq!(read(&case.data), case.expected, "{}", case.name);
            if let Some(expected) = &case.expected {
                assert_eq!(push_field(expected), case.data, "{}", case.name);
            }
        }
    }

    #[test]
    fn absent_payer_data_and_comment_are_left_out() {
        assert_eq!(
            push_field(&content(330, None, None, None)),
            json!({"v": 2, "amount_sat": 330})
        );
        assert_eq!(
            push_field(&content(1, Some("Alice"), None, Some("Hi"))),
            json!({"v": 2, "amount_sat": 1, "payer_data": {"name": "Alice"}, "comment": "Hi"})
        );
    }
}
