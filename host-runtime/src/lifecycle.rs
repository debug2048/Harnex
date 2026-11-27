//! Local Runtime readiness and bounded shutdown. Host adapters own leases, credentials and UI.
use crate::owned_process::OwnedChild;
use reqwest::blocking::Client;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::path::PathBuf;
use std::time::{Duration, Instant};

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RuntimeIdentity {
    pub scope_id: String,
    pub instance_id: String,
    pub runtime_profile: String,
    pub runtime_domain_id: String,
    pub project_root: Option<PathBuf>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProbeResponse {
    pub status: u16,
    pub scope_id: Option<String>,
    pub instance_id: Option<String>,
    pub body: Value,
}

fn response_identity_matches(expected: &RuntimeIdentity, response: &ProbeResponse) -> bool {
    response.status == 200
        && response.scope_id.as_deref() == Some(&expected.scope_id)
        && response.instance_id.as_deref() == Some(&expected.instance_id)
}

pub fn runtime_scope_matches(expected: &RuntimeIdentity, response: &ProbeResponse) -> bool {
    let scope = &response.body;
    !expected.scope_id.is_empty()
        && !expected.instance_id.is_empty()
        && !expected.runtime_domain_id.is_empty()
        && response_identity_matches(expected, response)
        && scope["scopeId"] == expected.scope_id
        && scope["instanceId"] == expected.instance_id
        && scope["runtimeProfile"] == expected.runtime_profile
        && scope["runtimeDomainId"] == expected.runtime_domain_id
        && match expected.runtime_profile.as_str() {
            "PERSONAL" => {
                expected.project_root.is_none() && scope.get("projectRoot") == Some(&Value::Null)
            }
            "PROJECT" => expected.project_root.as_ref().is_some_and(|expected_root| {
                scope["projectRoot"].as_str().is_some_and(|root| {
                    let (Ok(left), Ok(right)) = (
                        std::fs::canonicalize(root),
                        std::fs::canonicalize(expected_root),
                    ) else {
                        return false;
                    };
                    if cfg!(windows) {
                        left.to_string_lossy().to_lowercase()
                            == right.to_string_lossy().to_lowercase()
                    } else {
                        left == right
                    }
                })
            }),
            _ => false,
        }
}

pub fn runtime_ready_matches(
    expected: &RuntimeIdentity,
    scope: &ProbeResponse,
    health: &ProbeResponse,
) -> bool {
    runtime_scope_matches(expected, scope)
        && response_identity_matches(expected, health)
        && health.body["status"] == "UP"
}

/// No proxy or redirects: the response must come from the local child selected by its host.
pub fn probe_client() -> Result<Client, String> {
    Client::builder()
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_millis(1500))
        .build()
        .map_err(|e| e.to_string())
}

fn read_probe(
    client: &Client,
    url: &str,
    expected: &RuntimeIdentity,
    timeout: Duration,
) -> Option<ProbeResponse> {
    let response = client
        .get(url)
        .timeout(timeout.min(Duration::from_millis(1500)))
        .header("X-Harnex-Scope-Id", &expected.scope_id)
        .header("X-Harnex-Instance-Id", &expected.instance_id)
        .send()
        .ok()?;
    let mut snapshot = ProbeResponse {
        status: response.status().as_u16(),
        scope_id: response
            .headers()
            .get("X-Harnex-Scope-Id")
            .and_then(|v| v.to_str().ok())
            .map(str::to_owned),
        instance_id: response
            .headers()
            .get("X-Harnex-Instance-Id")
            .and_then(|v| v.to_str().ok())
            .map(str::to_owned),
        body: Value::Null,
    };
    if response_identity_matches(expected, &snapshot) {
        snapshot.body = response.json().ok()?;
    }
    Some(snapshot)
}

pub fn probe_runtime_ready(
    client: &Client,
    endpoint: &str,
    expected: &RuntimeIdentity,
    timeout: Duration,
) -> bool {
    if timeout.is_zero() {
        return false;
    }
    let start = Instant::now();
    let Some(scope) = read_probe(
        client,
        &format!("{endpoint}/api/v1/scope"),
        expected,
        timeout,
    ) else {
        return false;
    };
    if !runtime_scope_matches(expected, &scope) || start.elapsed() >= timeout {
        return false;
    }
    let Some(health) = read_probe(
        client,
        &format!("{endpoint}/actuator/health/readiness"),
        expected,
        timeout.saturating_sub(start.elapsed()),
    ) else {
        return false;
    };
    start.elapsed() < timeout && runtime_ready_matches(expected, &scope, &health)
}

#[derive(Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum StartupDecision {
    Pending,
    Ready,
    Cancelled,
    Exited,
    Timeout,
}

pub fn startup_decision(
    cancelled: bool,
    exited: bool,
    elapsed: Duration,
    timeout: Duration,
    ready: bool,
) -> StartupDecision {
    if cancelled {
        StartupDecision::Cancelled
    } else if exited {
        StartupDecision::Exited
    } else if elapsed >= timeout {
        StartupDecision::Timeout
    } else if ready {
        StartupDecision::Ready
    } else {
        StartupDecision::Pending
    }
}

pub struct StartupGuard {
    pub current: bool,
    pub exited: bool,
}

pub fn wait_for_runtime_ready(
    timeout: Duration,
    mut guard: impl FnMut() -> Result<StartupGuard, String>,
    mut probe: impl FnMut(Duration) -> bool,
) -> Result<StartupDecision, String> {
    let start = Instant::now();
    loop {
        let state = guard()?;
        let before = startup_decision(
            !state.current,
            state.exited,
            start.elapsed(),
            timeout,
            false,
        );
        if before != StartupDecision::Pending {
            return Ok(before);
        }
        let ready = probe(timeout.saturating_sub(start.elapsed()));
        let state = guard()?;
        let after = startup_decision(
            !state.current,
            state.exited,
            start.elapsed(),
            timeout,
            ready,
        );
        if after != StartupDecision::Pending {
            return Ok(after);
        }
        std::thread::sleep(Duration::from_millis(400).min(timeout.saturating_sub(start.elapsed())));
    }
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum Ownership {
    Owned,
    Attached,
}

pub struct StopPolicy {
    pub ownership: Ownership,
    pub grace: Duration,
    pub force_timeout: Duration,
    pub force_first: bool,
}
impl Default for StopPolicy {
    fn default() -> Self {
        Self {
            ownership: Ownership::Owned,
            grace: Duration::from_secs(5),
            force_timeout: Duration::from_secs(5),
            force_first: cfg!(windows),
        }
    }
}

/// Implementations may release a lease only after this coordinator has confirmed process exit.
pub trait StopRuntime {
    fn detach(&mut self) -> Result<(), String>;
    fn unpublish(&mut self) -> Result<(), String>;
    fn exited(&mut self) -> Result<bool, String>;
    fn drain(&mut self) -> Result<(), String>;
    fn terminate(&mut self, force: bool) -> Result<(), String>;
    fn wait_for_exit(&mut self, timeout: Duration) -> Result<bool, String>;
    fn release(&mut self) -> Result<(), String>;
    fn phase(&mut self, _phase: &str) {}
}

pub fn stop_runtime(host: &mut impl StopRuntime, policy: &StopPolicy) -> Result<bool, String> {
    if policy.ownership == Ownership::Attached {
        host.detach()?;
        return Ok(false);
    }
    host.unpublish()?;
    host.phase("DRAINING");
    let mut forced = false;
    if !host.exited()? {
        let _ = host.drain();
        host.phase("CLOSING");
        if !host.exited()? {
            forced = policy.force_first;
            let _ = host.terminate(forced);
            if !host.wait_for_exit(policy.grace)? {
                forced = true;
                let _ = host.terminate(true);
                if !host.wait_for_exit(policy.force_timeout)? {
                    host.phase("FAILED");
                    return Err("Runtime process did not exit; ownership retained".into());
                }
            }
        }
    }
    host.release()?;
    host.phase("CLOSED");
    Ok(forced)
}

struct ChildStop<'a>(&'a mut OwnedChild);
impl StopRuntime for ChildStop<'_> {
    fn detach(&mut self) -> Result<(), String> {
        Err("Owned child cannot detach".into())
    }
    fn unpublish(&mut self) -> Result<(), String> {
        Ok(())
    }
    fn drain(&mut self) -> Result<(), String> {
        Ok(())
    }
    fn release(&mut self) -> Result<(), String> {
        Ok(())
    }
    fn exited(&mut self) -> Result<bool, String> {
        self.0.tree_exited().map_err(|e| e.to_string())
    }
    fn terminate(&mut self, force: bool) -> Result<(), String> {
        self.0.terminate_tree(force).map_err(|e| e.to_string())
    }
    fn wait_for_exit(&mut self, timeout: Duration) -> Result<bool, String> {
        let start = Instant::now();
        while !self.exited()? && start.elapsed() < timeout {
            std::thread::sleep(Duration::from_millis(50));
        }
        self.exited()
    }
}

/// Process barrier for a local child in a dedicated process group. Callers drain and withdraw
/// their manifest first, then release their lease only on Ok. No unbounded Child::wait call.
pub fn stop_owned_child(child: &mut OwnedChild, policy: &StopPolicy) -> Result<bool, String> {
    if policy.ownership != Ownership::Owned {
        return Err("Cannot stop an attached Runtime process".into());
    }
    stop_runtime(&mut ChildStop(child), policy)
}
