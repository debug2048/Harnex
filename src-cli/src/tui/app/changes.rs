use super::*;

impl App {
    pub(super) fn open_changes(&mut self) -> Vec<Effect> {
        if let Some(run_id) = self.run.as_ref().map(|run| run.run_id.clone()) {
            self.overlay = Some(Overlay::Loading(PanelKind::Changes));
            self.push_notice("Loading this run's changes...");
            vec![Effect::LoadChanges(run_id)]
        } else {
            self.push_notice("No run selected");
            Vec::new()
        }
    }

    pub(super) fn handle_changes_key(
        &mut self,
        state: &mut ChangesState,
        key: KeyEvent,
    ) -> Vec<Effect> {
        if state.diff.is_some() {
            match key.code {
                KeyCode::Esc => {
                    state.diff = None;
                    state.scroll = 0;
                }
                KeyCode::Up => state.scroll = state.scroll.saturating_sub(1),
                KeyCode::Down => state.scroll = state.scroll.saturating_add(1),
                KeyCode::PageUp => state.scroll = state.scroll.saturating_sub(10),
                KeyCode::PageDown => state.scroll = state.scroll.saturating_add(10),
                KeyCode::Home => state.scroll = 0,
                _ => {}
            }
            self.overlay = Some(Overlay::Changes(state.clone()));
            return Vec::new();
        }
        match key.code {
            KeyCode::Esc => Vec::new(),
            KeyCode::Up => {
                state.selected = state.selected.saturating_sub(1);
                self.overlay = Some(Overlay::Changes(state.clone()));
                Vec::new()
            }
            KeyCode::Down => {
                state.selected =
                    (state.selected + 1).min(state.view.entries.len().saturating_sub(1));
                self.overlay = Some(Overlay::Changes(state.clone()));
                Vec::new()
            }
            KeyCode::Enter => state
                .view
                .entries
                .get(state.selected)
                .filter(|entry| entry.diff_available)
                .map(|entry| {
                    vec![Effect::LoadDiff {
                        run_id: state.view.run_id.clone(),
                        path: entry.path.clone(),
                    }]
                })
                .unwrap_or_else(|| {
                    self.overlay = Some(Overlay::Changes(state.clone()));
                    Vec::new()
                }),
            _ => {
                self.overlay = Some(Overlay::Changes(state.clone()));
                Vec::new()
            }
        }
    }

    pub fn set_changes(&mut self, view: ChangesView) {
        if !self.expects_panel(PanelKind::Changes) {
            return;
        }
        self.overlay = Some(Overlay::Changes(ChangesState {
            view,
            selected: 0,
            diff: None,
            scroll: 0,
        }));
    }

    pub fn set_diff(&mut self, diff: DiffView) {
        if let Some(Overlay::Changes(state)) = self.overlay.as_mut() {
            state.diff = Some(diff);
            state.scroll = 0;
        }
    }
}
