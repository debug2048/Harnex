// Local Runtime lifecycle shared by the Node Supervisor and the VS Code host.
// Host adapters retain credentials, leases, UI state and restart policy.
import { spawnSync } from 'node:child_process';
import { realpathSync } from 'node:fs';
import { performance } from 'node:perf_hooks';

export class RuntimeLifecycleError extends Error {
  constructor(code, message) { super(message); this.name = 'RuntimeLifecycleError'; this.code = code; }
}

function sameRoot(left, right) {
  if (typeof left !== 'string' || typeof right !== 'string') return false;
  try {
    const a = realpathSync.native(left), b = realpathSync.native(right);
    return process.platform === 'win32' ? a.toLowerCase() === b.toLowerCase() : a === b;
  } catch { return false; }
}

function responseIdentityMatches(expected, response) {
  return response?.status === 200 && response.scopeId === expected.scopeId
    && response.instanceId === expected.instanceId;
}

/** A listening port, a protocol 401, or an UP response alone cannot establish readiness. */
export function runtimeScopeMatches(expected, response) {
  const scope = response?.body;
  return Boolean(expected.scopeId && expected.instanceId && expected.runtimeDomainId
    && responseIdentityMatches(expected, response) && scope
    && scope.scopeId === expected.scopeId && scope.instanceId === expected.instanceId
    && scope.runtimeProfile === expected.runtimeProfile && scope.runtimeDomainId === expected.runtimeDomainId
    && (expected.runtimeProfile === 'PERSONAL'
      ? expected.projectRoot == null && scope.projectRoot === null
      : expected.runtimeProfile === 'PROJECT' && sameRoot(scope.projectRoot, expected.projectRoot)));
}

export function runtimeReadyMatches(expected, scope, health) {
  return runtimeScopeMatches(expected, scope) && responseIdentityMatches(expected, health) && health.body?.status === 'UP';
}

async function readProbe(url, expected, timeoutMs, signal) {
  const controller = new AbortController();
  const cancel = () => controller.abort();
  if (signal?.aborted) controller.abort();
  else signal?.addEventListener('abort', cancel, { once: true });
  const timer = setTimeout(cancel, Math.max(1, timeoutMs));
  try {
    const response = await fetch(url, {
      headers: { 'X-Harnex-Scope-Id': expected.scopeId, 'X-Harnex-Instance-Id': expected.instanceId },
      redirect: 'error', signal: controller.signal,
    });
    const snapshot = { status: response.status, scopeId: response.headers.get('X-Harnex-Scope-Id'),
      instanceId: response.headers.get('X-Harnex-Instance-Id'), body: null };
    if (!responseIdentityMatches(expected, snapshot)) { await response.body?.cancel(); return snapshot; }
    snapshot.body = await response.json();
    return snapshot;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', cancel);
  }
}

export async function probeRuntimeReady(port, expected, { timeoutMs = 3000, signal } = {}) {
  if (timeoutMs <= 0 || signal?.aborted) return false;
  const endpoint = `http://127.0.0.1:${port}`, deadline = performance.now() + timeoutMs;
  try {
    const scope = await readProbe(`${endpoint}/api/v1/scope`, expected, Math.min(1500, timeoutMs), signal);
    if (!runtimeScopeMatches(expected, scope) || signal?.aborted || performance.now() >= deadline) return false;
    const health = await readProbe(`${endpoint}/actuator/health/readiness`, expected,
      Math.min(1500, deadline - performance.now()), signal);
    return !signal?.aborted && performance.now() < deadline && runtimeReadyMatches(expected, scope, health);
  } catch { return false; }
}

// Also implemented by host-runtime::lifecycle and exercised with the same JSON scenarios.
export function startupDecision({ cancelled, exited, elapsedMs, timeoutMs, ready }) {
  if (cancelled) return 'cancelled';
  if (exited) return 'exited';
  if (elapsedMs >= timeoutMs) return 'timeout';
  return ready ? 'ready' : 'pending';
}

function delay(ms, signal) {
  if (signal?.aborted) return Promise.resolve();
  return new Promise(resolve => {
    const finish = () => { clearTimeout(timer); signal?.removeEventListener('abort', finish); resolve(); };
    const timer = setTimeout(finish, ms);
    signal?.addEventListener('abort', finish, { once: true });
  });
}

/** Recheck the exact child/generation after every probe, before a host may publish READY. */
export async function waitForRuntimeReady({ probe, exited, current = () => true, timeoutMs, intervalMs = 400,
  signal, now = () => performance.now(), sleep = delay }) {
  const started = now();
  const decide = ready => startupDecision({ cancelled: signal?.aborted || !current(), exited: exited(),
    elapsedMs: now() - started, timeoutMs, ready });
  while (true) {
    let result = decide(false);
    if (result !== 'pending') return result;
    const ready = await probe(Math.max(1, timeoutMs - (now() - started)), signal);
    result = decide(ready);
    if (result !== 'pending') return result;
    await sleep(Math.min(intervalMs, Math.max(0, timeoutMs - (now() - started))), signal);
  }
}

/** Ownership is explicit: attached connections may only detach, never drain or mutate a lease. */
export async function stopRuntime({ ownership, detach, unpublish, exited, drain, terminate, waitForExit, release,
  phase = () => {}, graceMs = 5000, forceMs = 5000, forceFirst = process.platform === 'win32' }) {
  if (ownership === 'attached') { await detach(); return { forced: false }; }
  if (ownership !== 'owned') throw new RuntimeLifecycleError('ownership_required', 'Runtime ownership is required');
  await unpublish();
  phase('DRAINING');
  let forced = false;
  if (!await exited()) {
    try { await drain(); } catch { /* The bounded process barrier remains authoritative. */ }
    phase('CLOSING');
    if (!await exited()) {
      forced = forceFirst;
      try { await terminate(forced); } catch { /* Verify exit even when signalling races with exit. */ }
      if (!await waitForExit(graceMs)) {
        forced = true;
        try { await terminate(true); } catch { /* Keep ownership if the force barrier fails. */ }
        if (!await waitForExit(forceMs)) {
          phase('FAILED');
          throw new RuntimeLifecycleError('close_failed', 'Runtime process did not exit; ownership retained');
        }
      }
    }
  }
  await release();
  phase('CLOSED');
  return { forced };
}

export function runtimeChildExited(child) {
  return !child.pid || child.exitCode !== null || child.signalCode !== null;
}

function ownedProcessExited(child) {
  if (!runtimeChildExited(child)) return false;
  if (process.platform === 'win32' || !child.pid) return true;
  try { process.kill(-child.pid, 0); return false; }
  catch (error) { return error.code === 'ESRCH'; }
}

/** Only call for a child launched by this host in its own POSIX process group. */
export function signalRuntimeTree(pid, force) {
  if (!pid) return;
  if (process.platform === 'win32') {
    const result = spawnSync('taskkill', ['/PID', String(pid), '/T', ...(force ? ['/F'] : [])],
      { stdio: 'ignore', windowsHide: true, timeout: 5000 });
    if (result.error) throw result.error;
  } else {
    try { process.kill(-pid, force ? 'SIGKILL' : 'SIGTERM'); }
    catch (error) {
      if (error.code !== 'ESRCH') throw error;
      try { process.kill(pid, force ? 'SIGKILL' : 'SIGTERM'); }
      catch (error) { if (error.code !== 'ESRCH') throw error; }
    }
  }
}

export async function stopOwnedRuntime(child, options = {}) {
  return stopRuntime({ unpublish: () => {}, drain: () => {}, release: () => {}, ...options, ownership: 'owned',
    exited: () => ownedProcessExited(child),
    terminate: force => signalRuntimeTree(child.pid, force),
    waitForExit: async timeoutMs => {
      const deadline = performance.now() + timeoutMs;
      while (!ownedProcessExited(child) && performance.now() < deadline) await delay(50);
      return ownedProcessExited(child);
    },
  });
}
