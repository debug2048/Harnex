use super::*;

impl App {
    pub(super) fn open_run_inputs(&mut self) -> Vec<Effect> {
        let run_id = self
            .live_run_id()
            .or_else(|| self.run.as_ref().map(|run| run.run_id.as_str()))
            .map(ToString::to_string);
        if let Some(run_id) = run_id {
            self.overlay = Some(Overlay::Loading(PanelKind::Inputs));
            vec![Effect::LoadRunInputs(run_id)]
        } else {
            self.push_notice("No run selected");
            Vec::new()
        }
    }

    pub(super) fn open_goal(&mut self) -> Vec<Effect> {
        if let Some(thread_id) = self.thread_id.clone() {
            self.overlay = Some(Overlay::Loading(PanelKind::Goal));
            vec![Effect::LoadGoal(thread_id)]
        } else {
            self.push_notice("No thread selected");
            Vec::new()
        }
    }

    pub(super) fn handle_run_inputs_key(
        &mut self,
        state: &mut RunInputsState,
        key: KeyEvent,
    ) -> Vec<Effect> {
        match key.code {
            KeyCode::Esc => Vec::new(),
            KeyCode::Up => {
                state.selected = state.selected.saturating_sub(1);
                self.overlay = Some(Overlay::RunInputs(state.clone()));
                Vec::new()
            }
            KeyCode::Down => {
                state.selected = (state.selected + 1).min(state.inputs.len().saturating_sub(1));
                self.overlay = Some(Overlay::RunInputs(state.clone()));
                Vec::new()
            }
            KeyCode::Char('d') => state
                .inputs
                .get(state.selected)
                .filter(|input| input.withdrawable())
                .map(|input| {
                    vec![Effect::WithdrawInput {
                        run_id: input.run_id.clone(),
                        input_id: input.input_id.clone(),
                    }]
                })
                .unwrap_or_else(|| {
                    self.push_notice("Only queued or held inputs can be withdrawn");
                    self.overlay = Some(Overlay::RunInputs(state.clone()));
                    Vec::new()
                }),
            _ => {
                self.overlay = Some(Overlay::RunInputs(state.clone()));
                Vec::new()
            }
        }
    }

    pub(super) fn handle_goal_key(&mut self, state: &mut GoalState, key: KeyEvent) -> Vec<Effect> {
        if state.reviewing {
            match key.code {
                KeyCode::Esc => state.reviewing = false,
                KeyCode::Enter if self.input_keys.is_send(key) => {
                    let feedback = state.feedback.take();
                    if let Some(run) = self.run.clone() {
                        return vec![Effect::GoalReview {
                            run,
                            decision: "feedback".to_string(),
                            feedback: Some(feedback),
                        }];
                    }
                }
                KeyCode::Backspace => state.feedback.backspace(),
                KeyCode::Delete => state.feedback.delete(),
                KeyCode::Left => state.feedback.left(),
                KeyCode::Right => state.feedback.right(),
                KeyCode::Char(character) if !key.modifiers.contains(KeyModifiers::CONTROL) => {
                    state.feedback.insert(character)
                }
                _ => {}
            }
            self.overlay = Some(Overlay::Goal(state.clone()));
            return Vec::new();
        }
        let Some(run) = self.run.clone() else {
            if key.code != KeyCode::Esc {
                self.overlay = Some(Overlay::Goal(state.clone()));
            }
            return Vec::new();
        };
        match key.code {
            KeyCode::Esc => Vec::new(),
            KeyCode::Char('p') => vec![Effect::GoalControl {
                run,
                action: "pause".to_string(),
            }],
            KeyCode::Char('r') => vec![Effect::GoalControl {
                run,
                action: "resume".to_string(),
            }],
            KeyCode::Char('c') => vec![Effect::GoalControl {
                run,
                action: "cancel".to_string(),
            }],
            KeyCode::Char('a') => vec![Effect::GoalReview {
                run,
                decision: "confirm".to_string(),
                feedback: None,
            }],
            KeyCode::Char('f') => {
                state.reviewing = true;
                self.overlay = Some(Overlay::Goal(state.clone()));
                Vec::new()
            }
            _ => {
                self.overlay = Some(Overlay::Goal(state.clone()));
                Vec::new()
            }
        }
    }

    pub fn set_run_inputs(&mut self, inputs: Vec<RunInputView>) {
        if !self.expects_panel(PanelKind::Inputs) {
            return;
        }
        self.overlay = Some(Overlay::RunInputs(RunInputsState {
            inputs,
            selected: 0,
        }));
    }

    pub fn set_goals(&mut self, goals: Vec<GoalView>) {
        self.goal = goals
            .iter()
            .find(|goal| !matches!(goal.status.as_str(), "COMPLETED" | "CANCELLED" | "FAILED"))
            .cloned()
            .or_else(|| goals.into_iter().next());
        if !self.expects_panel(PanelKind::Goal) {
            return;
        }
        if let Some(goal) = self.goal.clone() {
            self.overlay = Some(Overlay::Goal(GoalState {
                goal,
                feedback: Composer::default(),
                reviewing: false,
            }));
        } else {
            self.back();
            self.push_notice("No Goal for this thread | type /goal <objective> to create one");
        }
    }

    pub fn set_todos(&mut self, todos: Vec<TodoView>) {
        if !self.expects_panel(PanelKind::Todos) {
            return;
        }
        self.overlay = Some(Overlay::Todos(todos));
    }
}
