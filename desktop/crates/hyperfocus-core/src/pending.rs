use crate::plan::{Plan, ProtectionSettings};
use crate::timer::DelayDeadline;
use serde::{Deserialize, Serialize};

/// A loosening change waiting for its 6-hour delay.
/// Stored as operations (`base` + `target`) so later tightening is never undone.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
#[allow(clippy::large_enum_variant)]
pub enum PendingChange {
    /// `target == None` means delete. Dropped as stale if the plan no longer equals `base`.
    #[serde(rename_all = "camelCase")]
    Plan {
        id: String,
        deadline: DelayDeadline,
        base: Plan,
        target: Option<Plan>,
    },
    /// Applied per field group, and only where the current value still equals `base`.
    #[serde(rename_all = "camelCase")]
    Settings {
        id: String,
        deadline: DelayDeadline,
        base: ProtectionSettings,
        target: ProtectionSettings,
    },
}

impl PendingChange {
    pub fn id(&self) -> &str {
        match self {
            PendingChange::Plan { id, .. } | PendingChange::Settings { id, .. } => id,
        }
    }

    pub fn deadline(&self) -> DelayDeadline {
        match self {
            PendingChange::Plan { deadline, .. } | PendingChange::Settings { deadline, .. } => {
                *deadline
            }
        }
    }

    pub fn plan_id(&self) -> Option<&str> {
        match self {
            PendingChange::Plan { base, .. } => Some(&base.id),
            PendingChange::Settings { .. } => None,
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct PendingApplyResult {
    pub applied: Vec<PendingChange>,
    pub dropped: Vec<PendingChange>,
}
