use super::*;

impl App {
    pub fn push_notice(&mut self, message: impl Into<String>) {
        self.notice = Some((message.into(), Instant::now()));
    }

    pub fn sync_rail_width(&mut self, width: u16) {
        if self.rail_auto {
            self.details_open = width >= RAIL_MIN_WIDTH;
        }
    }

    pub(super) fn toggle_rail(&mut self) {
        self.rail_auto = false;
        self.details_open = !self.details_open;
        self.push_notice(if self.details_open {
            tf!(
                "Context rail shown at {RAIL_MIN_WIDTH}+ columns",
                "侧栏已显示（建议至少 {RAIL_MIN_WIDTH} 列）"
            )
        } else {
            "Context rail hidden | use rail-auto to restore responsive mode".to_string()
        });
    }

    pub(super) fn auto_rail(&mut self) {
        self.rail_auto = true;
        self.push_notice("Context rail follows terminal width");
    }

    pub fn expire_notice(&mut self) -> bool {
        let mut changed = false;
        if self
            .notice
            .as_ref()
            .is_some_and(|(_, at)| at.elapsed() > Duration::from_secs(5))
        {
            self.notice = None;
            changed = true;
        }
        if self
            .leader
            .is_some_and(|at| at.elapsed() > Duration::from_secs(2))
        {
            self.leader = None;
            changed = true;
        }
        changed
    }

    pub fn scroll_wheel(&mut self, up: bool) -> bool {
        let adjust = |value: &mut u16| {
            *value = if up {
                value.saturating_sub(3)
            } else {
                value.saturating_add(3)
            };
        };
        match self.overlay.as_mut() {
            None => {
                if up {
                    self.scroll.move_up(3);
                } else {
                    self.scroll.move_down(3);
                }
                if self.scroll.is_following() {
                    self.unread = 0;
                }
            }
            Some(Overlay::Help) => {
                if up {
                    self.help_scroll.move_up(3);
                } else {
                    self.help_scroll.move_down(3);
                }
            }
            Some(Overlay::Text(state)) => {
                if up {
                    state.scroll.move_up(3);
                } else {
                    state.scroll.move_down(3);
                }
            }
            Some(Overlay::Changes(state)) => adjust(&mut state.scroll),
            Some(Overlay::Interaction(state)) => adjust(&mut state.scroll),
            _ => return false,
        }
        true
    }

    pub fn handle_mouse(&mut self, event: MouseEvent) -> (bool, Vec<Effect>) {
        use super::super::mouse::Action;
        match self.mouse.handle(event) {
            Action::None => (false, Vec::new()),
            Action::Redraw => (true, Vec::new()),
            Action::Copy(text) => (
                true,
                vec![Effect::Copy {
                    text,
                    label: "selection",
                }],
            ),
            Action::Paste => (true, vec![Effect::PasteClipboard]),
            Action::Scroll(up) => {
                self.scroll_wheel(up);
                (true, Vec::new())
            }
        }
    }

    pub fn current_activity(&self) -> Option<String> {
        if !self.interactions.is_empty() {
            return Some(super::super::i18n::text("Waiting for you").into());
        }
        if !self
            .run
            .as_ref()
            .is_some_and(|run| run.is_live() && run.executing)
        {
            return None;
        }
        let tools = self
            .timeline
            .iter()
            .filter(|item| item.kind == TimelineKind::Tool && item.running)
            .collect::<Vec<_>>();
        if let Some(tool) = tools.first() {
            return Some(if tools.len() == 1 {
                format!("{}: {}", super::super::i18n::text("Tool"), tool.title)
            } else {
                format!(
                    "{}: {} (+{})",
                    super::super::i18n::text("Tool"),
                    tool.title,
                    tools.len() - 1
                )
            });
        }
        if self
            .timeline
            .iter()
            .any(|item| item.kind == TimelineKind::Assistant && item.running)
        {
            Some(super::super::i18n::text("Replying").into())
        } else if self
            .timeline
            .iter()
            .any(|item| item.kind == TimelineKind::Thinking && item.running)
        {
            Some(super::super::i18n::text("Thinking").into())
        } else {
            Some(super::super::i18n::text("Processing").into())
        }
    }
}
