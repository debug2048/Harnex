import { existsSync } from 'node:fs';
import { createBoundedLogStream } from './bounded-log.mjs';
import { randomUUID } from 'node:crypto';
import { finished } from 'node:stream/promises';
import { probeRuntimeReady, runtimeChildExited, waitForRuntimeReady } from './runtime-lifecycle.mjs';
import {
  attachTrustedRuntime, claimDomainOwnerSync, ensurePrivateDirectory, isDomainOwnerAlive, isPidAlive,
  personalRuntimeDomain, publishDomainManifestSync, readJsonSync, releaseDomainOwnerSync,
  unpublishDomainManifestSync,
} from './runtime-domain.mjs';

const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
// Boot-token sessions have a 2h idle limit and a 24h absolute lifetime. Renew on
// demand before either can expire, including the first request after host sleep.
const SESSION_REFRESH_MS = 60 * 60_000;
const sameRuntime = (left, right) => left && right && left.endpoint === right.endpoint
  && left.manifest.scopeId === right.manifest.scopeId && left.manifest.instanceId === right.manifest.instanceId;
const sessionChanged = () => Object.assign(new Error('Personal Runtime changed while renewing authentication'),
  { status: 409, code: 'runtime_instance_changed' });

/** One owned or attached personal process; selecting a project never changes this connection. */
export class PersonalRuntime {
  constructor({ userDataDir, ownerKind, launch, reservePort, stop, configRevision, timeoutMs = 120_000,
    onChange = () => {}, attach = attachTrustedRuntime, now = Date.now }) {
    this.paths = personalRuntimeDomain(userDataDir, ownerKind);
    Object.assign(this, { launch, reservePort, stop, configRevision, timeoutMs, onChange, attach, now });
    this.ownerInstanceId = randomUUID();
    this.lifecycle = 'CLOSED';
    this.session = null;
    this.sessionIssuedAt = 0;
    this.sessionRefresh = null;
    this.child = null;
    this.opening = null;
    this.closing = null;
    this.startupAbort = null;
    this.failureMessage = null;
  }

  view() {
    return { scopeId: this.paths.scopeId, runtimeProfile: 'PERSONAL', name: 'Personal',
      instanceId: this.session?.manifest.instanceId || null, state: this.lifecycle,
      failureMessage: this.failureMessage, owned: Boolean(this.child),
      endpoint: this.session?.endpoint || null };
  }

  change(state, failureMessage = null) {
    this.lifecycle = state;
    this.failureMessage = failureMessage;
    this.onChange(this.view());
  }

  setSession(session) {
    this.session = session;
    this.sessionIssuedAt = this.now();
  }

  /** Renew only the captured Runtime; never launch or adopt a replacement JVM. */
  async requestSession(expected = this.session, { refresh = false } = {}) {
    const current = this.session;
    if (this.lifecycle !== 'READY' || !sameRuntime(expected, current)) throw sessionChanged();
    if (this.sessionRefresh?.session === current) return this.sessionRefresh.promise;
    // A concurrent request may already have replaced the rejected credential.
    if (current !== expected || !refresh && this.now() - this.sessionIssuedAt < SESSION_REFRESH_MS) return current;
    const promise = (async () => {
      const renewed = await this.attach(this.paths.manifestFile);
      if (this.lifecycle !== 'READY' || this.session !== current || !sameRuntime(current, renewed)) throw sessionChanged();
      this.setSession(renewed);
      return renewed;
    })();
    const operation = { session: current, promise };
    this.sessionRefresh = operation;
    try { return await promise; }
    finally { if (this.sessionRefresh === operation) this.sessionRefresh = null; }
  }

  async open() {
    if (this.closing) await this.closing;
    if (this.opening) return this.opening;
    const startup = new AbortController();
    this.startupAbort = startup;
    this.opening = this.openInner(startup.signal).catch(error => {
      this.session = null;
      if (!startup.signal.aborted) this.change('FAILED', error.message);
      throw error;
    }).finally(() => { this.opening = null; if (this.startupAbort === startup) this.startupAbort = null; });
    return this.opening;
  }

  async openInner(signal) {
    const requireCurrent = () => { if (signal.aborted) throw new Error('Personal Runtime startup was cancelled'); };
    const paths = this.paths;
    if (this.session) {
      const session = await this.attach(paths.manifestFile);
      requireCurrent();
      this.setSession(session);
      this.change('READY');
      return this.view();
    }
    if (this.child) await this.closeInner(); // A failed prior child must cross the exit barrier before reopening.
    requireCurrent();
    this.change('OPENING');
    ensurePrivateDirectory(paths.dir);
    const deadline = Date.now() + this.timeoutMs;
    // A different host may be booting the shared process. Wait for its verified manifest;
    // never claim ownership from a live host just because its HTTP endpoint is not ready.
    while (true) {
      requireCurrent();
      const owner = readJsonSync(paths.ownerFile, null);
      if (owner && isDomainOwnerAlive(owner)) {
        if (existsSync(paths.manifestFile)) {
          const session = await this.attach(paths.manifestFile);
          requireCurrent();
          this.setSession(session);
          if (this.session.manifest.runtimeProfile !== 'PERSONAL'
              || this.session.manifest.scopeId !== paths.scopeId) throw new Error('personal Runtime identity mismatch');
          this.change('READY');
          return this.view();
        }
        if (Date.now() >= deadline) throw new Error('The personal Runtime is still owned by another host but is unavailable');
        await delay(200);
        continue;
      }
      try { claimDomainOwnerSync(paths, this.ownerInstanceId); break; }
      catch (error) {
        if (Date.now() >= deadline) throw error;
        await delay(200);
      }
    }
    const instanceId = randomUUID();
    let startupLog, portLease, startedChild;
    try {
      portLease = await this.reservePort();
      requireCurrent();
      const { port } = portLease;
      ensurePrivateDirectory(paths.logDir);
      const log = createBoundedLogStream(`${paths.logDir}/runtime.log`);
      startupLog = log;
      const child = await this.launch({ paths, port, instanceId, log });
      startedChild = child;
      this.child = child;
      child.once('close', () => {
        portLease.release();
        log.end();
      });
      child.once('exit', () => {
        if (this.child !== child) return;
        const unexpected = this.lifecycle === 'READY' && !this.closing;
        this.session = null;
        unpublishDomainManifestSync(paths);
        // Confirm cleanup automatically after a crash so another live host can recover personal space.
        // close still retains the captured child/lease if its process barrier fails.
        if (unexpected) void this.close('Personal Runtime exited').catch(error => this.change('FAILED', error.message));
        if (this.lifecycle !== 'CLOSING') this.change('FAILED', 'Personal Runtime exited');
      });
      let spawnError;
      child.once('error', error => { spawnError = error; });
      const ready = await waitForRuntimeReady({ timeoutMs: Math.max(0, deadline - Date.now()), signal,
        current: () => this.child === child, exited: () => runtimeChildExited(child) || Boolean(spawnError),
        probe: (timeoutMs, signal) => probeRuntimeReady(port, { scopeId: paths.scopeId, instanceId,
          runtimeProfile: 'PERSONAL', runtimeDomainId: paths.id, projectRoot: null }, { timeoutMs, signal }),
      });
      if (ready !== 'ready') throw spawnError || new Error(`Personal Runtime startup ${ready}; see its runtime log`);
      while (Date.now() < deadline) {
        requireCurrent();
        if (runtimeChildExited(child) || this.child !== child) throw new Error('Personal Runtime exited before readiness');
        try {
            publishDomainManifestSync(paths, {
              schemaVersion: 3, runtimeProfile: 'PERSONAL', scopeId: paths.scopeId, canonicalRoot: null,
              runtimeDomainId: paths.id, ownerKind: paths.ownerKind, ownerPid: process.pid,
              ownerInstanceId: this.ownerInstanceId, runtimePid: child.pid, instanceId,
              endpoint: `http://127.0.0.1:${port}`, lifecycle: 'READY', protocolVersion: '1.0',
              bootTokenFile: paths.bootTokenFile, configRevision: this.configRevision(), publishedAt: new Date().toISOString(),
            });
            const session = await this.attach(paths.manifestFile);
            requireCurrent();
            if (runtimeChildExited(child) || this.child !== child || Date.now() >= deadline) {
              throw Object.assign(new Error('Personal Runtime startup was superseded or timed out'), { fatal: true });
            }
            this.setSession(session);
            this.change('READY');
            return this.view();
        } catch (error) {
          unpublishDomainManifestSync(paths);
          if (signal.aborted || error.fatal) throw error;
        }
        await delay(200);
      }
      throw new Error('Personal Runtime did not become ready in time');
    } catch (error) {
      if (this.child) await this.closeInner();
      if (startupLog) {
        const closed = finished(startupLog).catch(() => {});
        startupLog.end();
        await closed;
      }
      releaseDomainOwnerSync(paths, this.ownerInstanceId);
      throw error;
    } finally {
      if (!startedChild || !isPidAlive(startedChild.pid)) portLease?.release();
    }
  }

  close(failureMessage = null) {
    if (this.closing) return this.closing;
    this.startupAbort?.abort();
    const opening = this.opening;
    this.closing = (async () => {
      // The cancelled startup cleans its captured child; it never calls this joining method.
      try { await opening; } catch {}
      await this.closeInner(failureMessage);
    })().finally(() => { this.closing = null; });
    return this.closing;
  }

  async closeInner(failureMessage = null) {
    // An attached client has no process or lease ownership, even when the shared Runtime is idle.
    if (!this.child) { this.session = null; this.change(failureMessage ? 'FAILED' : 'CLOSED', failureMessage); return; }
    this.change('CLOSING');
    const child = this.child;
    unpublishDomainManifestSync(this.paths);
    await this.stop(child, this.session, this.paths);
    if (isPidAlive(child.pid)) throw new Error('Personal Runtime did not exit; ownership retained');
    this.child = null;
    this.session = null;
    unpublishDomainManifestSync(this.paths);
    releaseDomainOwnerSync(this.paths, this.ownerInstanceId);
    this.change(failureMessage ? 'FAILED' : 'CLOSED', failureMessage);
  }
}
