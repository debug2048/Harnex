use super::*;

impl App {
    pub fn set_interactions(&mut self, interactions: Vec<InteractionView>) {
        self.interactions = interactions;
        self.dismissed_interactions
            .retain(|id| self.interactions.iter().any(|item| &item.call_id == id));
        if let Some(Overlay::Interaction(state)) = self.overlay.as_ref() {
            if !self.interactions.iter().any(|item| {
                item.call_id == state.interaction.call_id
                    && item.thread_id == state.interaction.thread_id
            }) {
                self.back();
            }
        }
        if self.overlay.is_none() {
            if let Some(interaction) = self
                .interactions
                .iter()
                .find(|item| !self.dismissed_interactions.contains(&item.call_id))
                .cloned()
            {
                self.overlay = Some(Overlay::Interaction(InteractionState {
                    scroll: 0,
                    interaction,
                    input: Composer::default(),
                    rejecting: false,
                }));
            }
        }
    }

    pub(super) fn handle_interaction_key(
        &mut self,
        state: &mut InteractionState,
        key: KeyEvent,
    ) -> Vec<Effect> {
        if key.code == KeyCode::Esc {
            return Vec::new();
        }
        let kind = state.interaction.kind.as_str();
        if kind == "approval" {
            if matches!(key.code, KeyCode::PageUp | KeyCode::PageDown) {
                state.scroll = if key.code == KeyCode::PageUp {
                    state.scroll.saturating_sub(8)
                } else {
                    state.scroll.saturating_add(8)
                };
                self.overlay = Some(Overlay::Interaction(state.clone()));
                return Vec::new();
            }
            let body = match key.code {
                KeyCode::Char('a') | KeyCode::Enter => {
                    Some(json!({"kind":"approval","decision":"allow"}))
                }
                KeyCode::Char('w') => {
                    if state
                        .interaction
                        .payload
                        .get("outsideWrite")
                        .and_then(Value::as_bool)
                        .unwrap_or(false)
                    {
                        Some(json!({"kind":"approval","decision":"allow"}))
                    } else {
                        Some(json!({"kind":"approval","decision":"allow","whitelist":true}))
                    }
                }
                KeyCode::Char('d') => Some(json!({"kind":"approval","decision":"deny"})),
                _ => None,
            };
            if let Some(body) = body {
                return vec![Effect::ResolveInteraction {
                    interaction: state.interaction.clone(),
                    body,
                }];
            }
        } else if kind == "plan_review" && !state.rejecting {
            match key.code {
                KeyCode::Char('a') | KeyCode::Enter => {
                    return vec![Effect::ResolveInteraction {
                        interaction: state.interaction.clone(),
                        body: json!({"kind":"plan_review","decision":"approve"}),
                    }];
                }
                KeyCode::Char('r') => state.rejecting = true,
                _ => {}
            }
        } else {
            match key.code {
                KeyCode::Enter if self.input_keys.is_send(key) => {
                    let input = state.input.take();
                    if kind == "question" && input.trim().is_empty() {
                        self.overlay = Some(Overlay::Interaction(state.clone()));
                        return Vec::new();
                    }
                    let body = if kind == "question" {
                        json!({"kind":"question","answer":input})
                    } else {
                        json!({"kind":"plan_review","decision":"reject","feedback":input})
                    };
                    return vec![Effect::ResolveInteraction {
                        interaction: state.interaction.clone(),
                        body,
                    }];
                }
                KeyCode::Backspace => state.input.backspace(),
                KeyCode::Delete => state.input.delete(),
                KeyCode::Left => state.input.left(),
                KeyCode::Right => state.input.right(),
                KeyCode::Char(character) if !key.modifiers.contains(KeyModifiers::CONTROL) => {
                    state.input.insert(character)
                }
                _ => {}
            }
        }
        self.overlay = Some(Overlay::Interaction(state.clone()));
        Vec::new()
    }
}
