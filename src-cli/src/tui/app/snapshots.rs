use super::*;

impl App {
    pub(super) fn handle_snapshots_key(
        &mut self,
        state: &mut SnapshotsState,
        key: KeyEvent,
    ) -> Vec<Effect> {
        match key.code {
            KeyCode::Esc => Vec::new(),
            KeyCode::Up => {
                state.selected = state.selected.saturating_sub(1);
                self.overlay = Some(Overlay::Snapshots(state.clone()));
                Vec::new()
            }
            KeyCode::Down => {
                state.selected = (state.selected + 1).min(state.snapshots.len().saturating_sub(1));
                self.overlay = Some(Overlay::Snapshots(state.clone()));
                Vec::new()
            }
            KeyCode::Char('c') | KeyCode::Char('r') => {
                let mode = if key.code == KeyCode::Char('r') {
                    "conversation_and_files"
                } else {
                    "conversation_only"
                };
                match (
                    self.thread_id.clone(),
                    state.snapshots.get(state.selected).cloned(),
                ) {
                    (Some(thread_id), Some(snapshot)) => vec![Effect::LoadRestorePlan {
                        thread_id,
                        snapshot,
                        mode: mode.to_string(),
                    }],
                    _ => Vec::new(),
                }
            }
            KeyCode::Char('b') => {
                match (self.thread_id.clone(), state.snapshots.get(state.selected)) {
                    (Some(thread_id), Some(snapshot)) => vec![Effect::BranchSnapshot {
                        thread_id,
                        seq: snapshot.seq,
                    }],
                    _ => Vec::new(),
                }
            }
            _ => {
                self.overlay = Some(Overlay::Snapshots(state.clone()));
                Vec::new()
            }
        }
    }

    pub(super) fn handle_restore_key(&mut self, state: RestoreState, key: KeyEvent) -> Vec<Effect> {
        match key.code {
            KeyCode::Enter => self
                .thread_id
                .clone()
                .map(|thread_id| {
                    vec![Effect::RestoreSnapshot {
                        thread_id,
                        seq: state.snapshot.seq,
                        mode: state.plan.mode.clone(),
                        history_revision: state.plan.history_revision,
                        command_id: uuid::Uuid::new_v4().to_string(),
                    }]
                })
                .unwrap_or_default(),
            KeyCode::Esc => Vec::new(),
            _ => {
                self.overlay = Some(Overlay::Restore(state));
                Vec::new()
            }
        }
    }

    pub fn set_snapshots(&mut self, snapshots: Vec<SnapshotView>) {
        if !self.expects_panel(PanelKind::Snapshots) {
            return;
        }
        self.overlay = Some(Overlay::Snapshots(SnapshotsState {
            snapshots,
            selected: 0,
        }));
    }

    pub fn set_restore_plan(&mut self, snapshot: SnapshotView, plan: RestorePlanView) {
        if !self.expects_panel(PanelKind::Restore) {
            return;
        }
        self.overlay = Some(Overlay::Restore(RestoreState { snapshot, plan }));
    }
}
