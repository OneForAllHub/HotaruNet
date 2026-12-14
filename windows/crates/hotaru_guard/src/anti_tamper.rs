//! Runtime environment guard state for `hotaru_guard`.
//! Vault scrambling (`VAULT_DATA`) and AES-256-GCM decryption remain enforced without
//! invoking Windows NT debug-port or process-module enumeration APIs that trigger
//! antivirus machine-learning false positives (`Bearfoos.A!ml`) on unsigned binaries.

use std::cell::Cell;

thread_local! {
    static TEST_FORCE_TAMPERED: Cell<bool> = const { Cell::new(false) };
}

#[cfg(test)]
pub(crate) fn set_test_tamper_override(forced: bool) {
    TEST_FORCE_TAMPERED.with(|c| c.set(forced));
}

#[inline(never)]
pub fn is_environment_compromised() -> bool {
    TEST_FORCE_TAMPERED.with(|c| c.get())
}
