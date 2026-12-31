use crate::crc32::crc32_ieee;
use crate::pending::PendingChange;
use crate::plan::{Plan, ProtectionSettings};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

pub const POLICY_ENVELOPE_SCHEMA_VERSION: u32 = 2;

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PolicyEnvelopeWire {
    schema: u32,
    crc32: u32,
    payload: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct PolicyPayloadWire {
    plans: Vec<serde_json::Value>,
    settings: serde_json::Value,
    #[serde(default)]
    pending: Vec<serde_json::Value>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DecodedPolicyDocument {
    pub plans: Vec<Plan>,
    pub skipped_plans: usize,
    pub settings: ProtectionSettings,
    pub pending: Vec<PendingChange>,
    pub minor_problems: Vec<String>,
}

/// Pure-Rust CRC32-protected schema-v2 envelope matching Android's `PolicyEnvelope` integrity rules:
/// - Corrupt JSON, unsupported schema, or CRC32 mismatch fails the envelope so storage can restore
///   from the verified backup.
/// - Within a CRC32-valid envelope, individual bad/duplicate plans are skipped leniently and strict
///   plans with short guards are raised to the 30-minute minimum instead of discarding all plans.
pub struct PolicyEnvelope;

impl PolicyEnvelope {
    pub fn encode(
        plans: &[Plan],
        settings: &ProtectionSettings,
        pending: &[PendingChange],
    ) -> Result<Vec<u8>, String> {
        let mut seen = HashSet::new();
        for p in plans {
            p.require_savable()?;
            if !seen.insert(p.id.as_str()) {
                return Err("شناسهٔ طرح‌ها تکراری است.".to_string());
            }
        }
        if settings.lock_hours_start == settings.lock_hours_end {
            return Err(crate::plan::PolicyMessages::SAME_START_END.to_string());
        }

        let plan_vals: Result<Vec<serde_json::Value>, _> =
            plans.iter().map(serde_json::to_value).collect();
        let settings_val = serde_json::to_value(settings)
            .map_err(|e| format!("تبدیل تنظیمات به JSON ناموفق بود: {e}"))?;
        let pending_vals: Result<Vec<serde_json::Value>, _> =
            pending.iter().map(serde_json::to_value).collect();

        let payload = PolicyPayloadWire {
            plans: plan_vals.map_err(|e| format!("تبدیل طرح‌ها به JSON ناموفق بود: {e}"))?,
            settings: settings_val,
            pending: pending_vals
                .map_err(|e| format!("تبدیل درخواست‌های در انتظار ناموفق بود: {e}"))?,
        };
        let payload_str = serde_json::to_string(&payload)
            .map_err(|e| format!("سریال‌سازی بسته داده ناموفق بود: {e}"))?;
        let crc = crc32_ieee(payload_str.as_bytes());
        let wire = PolicyEnvelopeWire {
            schema: POLICY_ENVELOPE_SCHEMA_VERSION,
            crc32: crc,
            payload: payload_str,
        };
        serde_json::to_vec(&wire).map_err(|e| format!("سریال‌سازی پاکت CRC32 ناموفق بود: {e}"))
    }

    pub fn decode(bytes: &[u8]) -> Result<DecodedPolicyDocument, String> {
        let wire: PolicyEnvelopeWire = serde_json::from_slice(bytes)
            .map_err(|_| "فایل دادهٔ طرح‌ها خراب یا ناخوانا است.".to_string())?;
        if wire.schema == 0 || wire.schema > POLICY_ENVELOPE_SCHEMA_VERSION {
            return Err(format!("نسخهٔ فایل داده پشتیبانی نمی‌شود ({}).", wire.schema));
        }
        let actual_crc = crc32_ieee(wire.payload.as_bytes());
        if actual_crc != wire.crc32 {
            return Err("خرابی فایل داده (عدم تطابق CRC32).".to_string());
        }

        let payload: PolicyPayloadWire = serde_json::from_str(&wire.payload)
            .map_err(|_| "محتوای داخلی فایل داده خراب است.".to_string())?;

        let mut plans = Vec::new();
        let mut seen = HashSet::new();
        let mut skipped_plans = 0usize;
        for val in payload.plans {
            match serde_json::from_value::<Plan>(val) {
                Ok(p) if p.validate().is_ok() => {
                    let raised = p.with_minimum_guard();
                    if seen.insert(raised.id.clone()) {
                        plans.push(raised);
                    } else {
                        skipped_plans += 1;
                    }
                }
                _ => {
                    skipped_plans += 1;
                }
            }
        }

        let mut minor_problems = Vec::new();
        let settings = match serde_json::from_value::<ProtectionSettings>(payload.settings) {
            Ok(mut s) => {
                if s.lock_hours_start == s.lock_hours_end {
                    let d = ProtectionSettings::default();
                    s.lock_hours_start = d.lock_hours_start;
                    s.lock_hours_end = d.lock_hours_end;
                    minor_problems.push("ساعت‌های قفل نامعتبر بود و به پیش‌فرض برگشت.".to_string());
                }
                s
            }
            Err(_) => {
                minor_problems.push("تنظیمات ذخیره‌شده خراب بود.".to_string());
                ProtectionSettings::default()
            }
        };

        let mut pending = Vec::new();
        for val in payload.pending {
            if let Ok(change) = serde_json::from_value::<PendingChange>(val) {
                pending.push(change);
            }
            // Unreadable loosening requests are dropped cleanly (tightening direction).
        }

        Ok(DecodedPolicyDocument {
            plans,
            skipped_plans,
            settings,
            pending,
            minor_problems,
        })
    }
}
