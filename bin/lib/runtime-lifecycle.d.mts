import type { ChildProcess } from 'node:child_process';

export interface RuntimeIdentity {
  scopeId: string;
  instanceId: string;
  runtimeProfile: 'PROJECT' | 'PERSONAL';
  runtimeDomainId: string;
  projectRoot: string | null;
}
export interface ProbeResponse { status: number; scopeId: string | null; instanceId: string | null; body: unknown }
export class RuntimeLifecycleError extends Error { readonly code: string; constructor(code: string, message: string) }
export function runtimeScopeMatches(expected: RuntimeIdentity, response: ProbeResponse): boolean;
export function runtimeReadyMatches(expected: RuntimeIdentity, scope: ProbeResponse, health: ProbeResponse): boolean;
export function probeRuntimeReady(port: number, expected: RuntimeIdentity, options?: { timeoutMs?: number; signal?: AbortSignal }): Promise<boolean>;
export type StartupDecision = 'pending' | 'ready' | 'cancelled' | 'exited' | 'timeout';
export function startupDecision(observation: { cancelled: boolean; exited: boolean; elapsedMs: number; timeoutMs: number; ready: boolean }): StartupDecision;
export function waitForRuntimeReady(options: {
  probe: (remainingMs: number, signal?: AbortSignal) => Promise<boolean>;
  exited: () => boolean;
  current?: () => boolean;
  timeoutMs: number;
  intervalMs?: number;
  signal?: AbortSignal;
  now?: () => number;
  sleep?: (milliseconds: number, signal?: AbortSignal) => Promise<void>;
}): Promise<Exclude<StartupDecision, 'pending'>>;
export function runtimeChildExited(child: ChildProcess): boolean;
export function signalRuntimeTree(pid: number, force: boolean): void;
export interface StopHooks {
  unpublish?: () => void | Promise<void>;
  drain?: () => void | Promise<void>;
  release?: () => void | Promise<void>;
  phase?: (phase: 'DRAINING' | 'CLOSING' | 'CLOSED' | 'FAILED') => void;
  graceMs?: number;
  forceMs?: number;
  forceFirst?: boolean;
}
export function stopOwnedRuntime(child: ChildProcess, options?: StopHooks): Promise<{ forced: boolean }>;
export interface OwnedStopHooks extends StopHooks {
  ownership: 'owned';
  unpublish: () => void | Promise<void>;
  exited: () => boolean | Promise<boolean>;
  drain: () => void | Promise<void>;
  terminate: (force: boolean) => void | Promise<void>;
  waitForExit: (timeoutMs: number) => boolean | Promise<boolean>;
  release: () => void | Promise<void>;
}
export function stopRuntime(options: OwnedStopHooks | { ownership: 'attached'; detach: () => void | Promise<void> }): Promise<{ forced: boolean }>;
