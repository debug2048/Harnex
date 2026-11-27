use super::*;

impl App {
    pub(super) fn open_help(&mut self) {
        if matches!(self.overlay, Some(Overlay::Help)) {
            self.back();
        } else {
            if let Some(overlay) = self.overlay.take() {
                self.navigation.push(overlay);
            }
            self.help_scroll.first();
            self.overlay = Some(Overlay::Help);
        }
    }

    pub fn open_text(&mut self, title: String, text: String, draft: bool) {
        if let Some(overlay) = self.overlay.take() {
            self.navigation.push(overlay);
        }
        let scroll = TranscriptScroll::default();
        scroll.first();
        self.overlay = Some(Overlay::Text(TextView {
            title,
            text,
            scroll,
            draft,
        }));
    }

    pub fn back(&mut self) {
        self.overlay = self.navigation.pop();
    }

    pub fn close_navigation(&mut self) {
        self.overlay = None;
        self.navigation.clear();
    }

    pub(super) fn child_picker(&mut self, parent: &PickerState, kind: PickerKind) {
        self.navigation.push(Overlay::Picker(parent.clone()));
        self.overlay = Some(Overlay::Picker(PickerState {
            kind,
            query: String::new(),
            selected: 0,
        }));
    }

    pub fn expects_panel(&self, kind: PanelKind) -> bool {
        match &self.overlay {
            Some(Overlay::Loading(expected)) => *expected == kind,
            Some(Overlay::Changes(_)) => kind == PanelKind::Changes,
            Some(Overlay::RunInputs(_)) => kind == PanelKind::Inputs,
            Some(Overlay::Snapshots(_)) => kind == PanelKind::Snapshots,
            Some(Overlay::Restore(_)) => kind == PanelKind::Restore,
            Some(Overlay::Goal(_)) => kind == PanelKind::Goal,
            Some(Overlay::Todos(_)) => kind == PanelKind::Todos,
            _ => false,
        }
    }

    pub fn panel_error(&mut self, kind: PanelKind, message: String) {
        if matches!(&self.overlay, Some(Overlay::Loading(expected)) if *expected == kind) {
            self.back();
        }
        self.push_notice(message);
    }

    pub(super) fn handle_overlay_key(&mut self, key: KeyEvent) -> Vec<Effect> {
        let overlay = self.overlay.take().expect("overlay exists");
        if key.code == KeyCode::Esc {
            match overlay {
                Overlay::Changes(mut state) if state.diff.is_some() => {
                    state.diff = None;
                    state.scroll = 0;
                    self.overlay = Some(Overlay::Changes(state));
                }
                Overlay::Goal(mut state) if state.reviewing => {
                    state.reviewing = false;
                    self.overlay = Some(Overlay::Goal(state));
                }
                Overlay::Interaction(mut state) if state.rejecting => {
                    state.rejecting = false;
                    self.overlay = Some(Overlay::Interaction(state));
                }
                Overlay::Interaction(state) => {
                    self.dismissed_interactions.push(state.interaction.call_id);
                    self.back();
                }
                _ => self.back(),
            }
            return Vec::new();
        }
        let previous = overlay.clone();
        let effects = match overlay {
            Overlay::Loading(kind) => {
                self.overlay = Some(Overlay::Loading(kind));
                Vec::new()
            }
            Overlay::Help => {
                match key.code {
                    KeyCode::Up => self.help_scroll.move_up(1),
                    KeyCode::Down => self.help_scroll.move_down(1),
                    KeyCode::PageUp => self.help_scroll.move_up(self.help_scroll.page_size()),
                    KeyCode::PageDown => self.help_scroll.move_down(self.help_scroll.page_size()),
                    KeyCode::Home => self.help_scroll.first(),
                    KeyCode::End => self.help_scroll.follow(),
                    _ => {}
                }
                if !matches!(key.code, KeyCode::Esc | KeyCode::Char('?')) {
                    self.overlay = Some(Overlay::Help);
                }
                Vec::new()
            }
            Overlay::ConfirmYolo => match key.code {
                KeyCode::Char('y') | KeyCode::Enter => {
                    self.permission_mode = "yolo".to_string();
                    self.back();
                    self.push_notice("Full access enabled | Runtime denylist still applies");
                    self.thread_id
                        .clone()
                        .map(|thread_id| {
                            vec![Effect::SetPermissionMode {
                                thread_id,
                                mode: "yolo".to_string(),
                            }]
                        })
                        .unwrap_or_default()
                }
                KeyCode::Esc | KeyCode::Char('n') => {
                    self.back();
                    Vec::new()
                }
                _ => {
                    self.overlay = Some(Overlay::ConfirmYolo);
                    Vec::new()
                }
            },
            Overlay::ConfirmExit => match key.code {
                KeyCode::Char('c') => {
                    let mut effects = self
                        .live_run_id()
                        .map(|run| vec![Effect::CancelRun(run.to_string())])
                        .unwrap_or_default();
                    effects.push(Effect::Quit);
                    effects
                }
                KeyCode::Char('e') | KeyCode::Enter => vec![Effect::Quit],
                KeyCode::Esc | KeyCode::Char('b') => Vec::new(),
                _ => {
                    self.overlay = Some(Overlay::ConfirmExit);
                    Vec::new()
                }
            },
            Overlay::Text(state) => {
                match key.code {
                    KeyCode::Up => state.scroll.move_up(1),
                    KeyCode::Down => state.scroll.move_down(1),
                    KeyCode::PageUp => state.scroll.move_up(state.scroll.page_size()),
                    KeyCode::PageDown => state.scroll.move_down(state.scroll.page_size()),
                    KeyCode::Home => state.scroll.first(),
                    KeyCode::End => state.scroll.follow(),
                    KeyCode::Char('c') => {
                        let effect = Effect::Copy {
                            text: state.text.clone(),
                            label: "Text",
                        };
                        self.overlay = Some(Overlay::Text(state));
                        return vec![effect];
                    }
                    KeyCode::Char('e') if state.draft => {
                        self.back();
                        return vec![Effect::EditDraft];
                    }
                    _ => {}
                }
                self.overlay = Some(Overlay::Text(state));
                Vec::new()
            }
            Overlay::Picker(mut picker) => self.handle_picker_key(&mut picker, key),
            Overlay::Interaction(mut interaction) => {
                self.handle_interaction_key(&mut interaction, key)
            }
            Overlay::Changes(mut changes) => self.handle_changes_key(&mut changes, key),
            Overlay::RunInputs(mut inputs) => self.handle_run_inputs_key(&mut inputs, key),
            Overlay::Snapshots(mut snapshots) => self.handle_snapshots_key(&mut snapshots, key),
            Overlay::Restore(restore) => self.handle_restore_key(restore, key),
            Overlay::Goal(mut goal) => self.handle_goal_key(&mut goal, key),
            Overlay::Todos(todos) => {
                if key.code != KeyCode::Esc {
                    self.overlay = Some(Overlay::Todos(todos));
                }
                Vec::new()
            }
            Overlay::Context => {
                if key.code != KeyCode::Esc {
                    self.overlay = Some(Overlay::Context);
                }
                Vec::new()
            }
        };
        if self.overlay.is_none() {
            if effects.iter().any(|effect| {
                matches!(
                    effect,
                    Effect::LoadDiff { .. }
                        | Effect::WithdrawInput { .. }
                        | Effect::GoalControl { .. }
                        | Effect::GoalReview { .. }
                )
            }) {
                self.overlay = Some(previous);
            } else if effects
                .iter()
                .any(|effect| matches!(effect, Effect::LoadRestorePlan { .. }))
            {
                self.navigation.push(previous);
                self.overlay = Some(Overlay::Loading(PanelKind::Restore));
            } else if effects.iter().any(|effect| {
                matches!(
                    effect,
                    Effect::RestoreSnapshot { .. } | Effect::BranchSnapshot { .. }
                )
            }) {
                self.navigation.push(previous);
                self.overlay = Some(Overlay::Loading(PanelKind::Thread));
            } else {
                self.back();
            }
        }
        effects
    }
}
