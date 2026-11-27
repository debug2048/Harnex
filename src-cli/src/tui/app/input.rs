use super::*;

impl App {
    pub(super) fn request_quit(&mut self) -> Vec<Effect> {
        self.leader = None;
        if self.live_run_id().is_some() && !self.attached
            || self.background_active
            || self.submitting_input()
        {
            if !matches!(self.overlay, Some(Overlay::ConfirmExit)) {
                if let Some(overlay) = self.overlay.take() {
                    self.navigation.push(overlay);
                }
            }
            self.overlay = Some(Overlay::ConfirmExit);
            Vec::new()
        } else {
            vec![Effect::Quit]
        }
    }

    pub(super) fn preview_draft(&mut self) {
        self.open_text(
            super::super::i18n::text("Draft preview").into(),
            self.composer.text.clone(),
            true,
        );
    }

    pub(super) fn clear_draft(&mut self) {
        self.composer.clear();
        self.input_history.detach();
        self.push_notice("Draft cleared | Ctrl+Z undo | Ctrl+X → Q exit");
    }

    pub fn handle_key(&mut self, key: KeyEvent) -> Vec<Effect> {
        if self.mouse.selection.is_some() {
            let text = self.mouse.take_text();
            if key.code == KeyCode::Esc {
                return Vec::new();
            }
            if key.code == KeyCode::Char('c') && key.modifiers.contains(KeyModifiers::CONTROL) {
                return text
                    .map(|text| {
                        vec![Effect::Copy {
                            text,
                            label: "selection",
                        }]
                    })
                    .unwrap_or_default();
            }
        }
        let revision = self.composer.revision;
        let effects = self.handle_key_inner(key);
        if self.composer.revision != revision && !matches!(key.code, KeyCode::Up | KeyCode::Down) {
            self.input_history.detach();
        }
        effects
    }

    pub(super) fn handle_key_inner(&mut self, key: KeyEvent) -> Vec<Effect> {
        if key.code == KeyCode::F(3) {
            self.leader = None;
            return self.open_efforts();
        }
        if key.code == KeyCode::F(1) {
            self.leader = None;
            self.open_help();
            return Vec::new();
        }
        if key.code == KeyCode::F(2) {
            self.leader = None;
            return if key.modifiers.contains(KeyModifiers::SHIFT) {
                self.cycle_recent_model()
            } else {
                self.open_models()
            };
        }
        if key.modifiers == KeyModifiers::CONTROL && key.code == KeyCode::Char('p') {
            self.leader = None;
            self.navigation.clear();
            self.overlay = Some(Overlay::Picker(PickerState {
                kind: PickerKind::Commands,
                query: String::new(),
                selected: 0,
            }));
            return Vec::new();
        }
        if key.modifiers == KeyModifiers::CONTROL && key.code == KeyCode::Char('x') {
            self.leader = Some(Instant::now());
            return Vec::new();
        }
        if self.leader.take().is_some() {
            return match key.code {
                KeyCode::Char('q' | 'Q') => self.request_quit(),
                KeyCode::Char('c' | 'C') => {
                    self.clear_draft();
                    Vec::new()
                }
                KeyCode::Char('e' | 'E') => vec![Effect::EditDraft],
                KeyCode::Char('v' | 'V') => {
                    self.preview_draft();
                    Vec::new()
                }
                KeyCode::Char('y' | 'Y') => self.copy_answer(),
                KeyCode::Char('m' | 'M') => self.open_models(),
                KeyCode::Char('r' | 'R') => self.open_efforts(),
                KeyCode::Esc => Vec::new(),
                KeyCode::Char('d' | 'D') if self.agent_available => self.open_changes(),
                KeyCode::Char('i' | 'I') => self.queue_follow_up(),
                KeyCode::Char('k' | 'K') if self.agent_available => {
                    self.overlay = Some(Overlay::Picker(PickerState {
                        kind: PickerKind::Skills,
                        query: String::new(),
                        selected: 0,
                    }));
                    vec![Effect::LoadSkills]
                }
                KeyCode::Char('u' | 'U') if self.agent_available => {
                    self.overlay = Some(Overlay::Picker(PickerState {
                        kind: PickerKind::Toolsets,
                        query: String::new(),
                        selected: 0,
                    }));
                    vec![Effect::LoadToolsets]
                }
                _ => {
                    self.push_notice("Unknown Ctrl+X chord | F1 shortcuts");
                    Vec::new()
                }
            };
        }
        if key.modifiers == KeyModifiers::CONTROL && key.code == KeyCode::Char('r') {
            return self.open_history();
        }
        let editor = match self.overlay.as_mut() {
            None => Some(&mut self.composer),
            Some(Overlay::Interaction(state))
                if state.interaction.kind == "question" || state.rejecting =>
            {
                Some(&mut state.input)
            }
            Some(Overlay::Goal(state)) if state.reviewing => Some(&mut state.feedback),
            _ => None,
        };
        let edited = editor.is_some_and(|editor| {
            if self.input_keys.is_newline(key) {
                editor.insert_newline();
                true
            } else {
                editor.edit_key(key)
            }
        });
        if edited {
            return Vec::new();
        }
        if !self.agent_available
            && (key.code == KeyCode::BackTab
                || key.modifiers == KeyModifiers::CONTROL
                    && matches!(key.code, KeyCode::Char('g' | 't')))
        {
            self.leader = None;
            self.push_notice("Agent controls require a project space");
            return Vec::new();
        }
        if self.overlay.is_some() {
            return self.handle_overlay_key(key);
        }
        match (key.code, key.modifiers) {
            (KeyCode::F(6), _) => {
                if !self.can_switch_scope {
                    self.push_notice("This terminal is attached to a fixed Runtime; open standalone `harnex tui --conversation` for personal conversations");
                } else if self.pending_create.is_some() || self.pending_run_input.is_some() {
                    self.push_notice(
                        "Wait for the submitted message to be accepted before switching",
                    );
                } else {
                    self.switch_scope = true;
                    self.should_quit = true;
                }
                Vec::new()
            }
            (KeyCode::Char('c'), KeyModifiers::CONTROL) => {
                if let Some(run_id) = self.live_run_id().map(ToString::to_string) {
                    self.push_notice("Cancelling current run...");
                    vec![Effect::CancelRun(run_id)]
                } else {
                    self.composer.clear();
                    self.push_notice("Input cleared | Ctrl+D exits");
                    Vec::new()
                }
            }
            (KeyCode::Char('d'), KeyModifiers::CONTROL) => {
                if self.composer.text.is_empty() {
                    self.request_quit()
                } else {
                    if self.composer.cursor >= self.composer.text.len() {
                        self.push_notice("Draft is not empty | Ctrl+X → Q exit | Ctrl+X → C clear");
                    } else {
                        self.composer.delete();
                    }
                    Vec::new()
                }
            }
            (KeyCode::Char('p'), KeyModifiers::CONTROL) => {
                self.overlay = Some(Overlay::Picker(PickerState {
                    kind: PickerKind::Commands,
                    query: String::new(),
                    selected: 0,
                }));
                Vec::new()
            }
            (KeyCode::Char('n'), KeyModifiers::CONTROL) => {
                if let Some(reason) = self.command_reason("new") {
                    self.push_notice(reason);
                } else {
                    self.new_thread();
                }
                Vec::new()
            }
            (KeyCode::Char('o'), KeyModifiers::CONTROL) => {
                self.show_thinking = !self.show_thinking;
                self.push_notice(if self.show_thinking {
                    "Thinking expanded"
                } else {
                    "Thinking collapsed"
                });
                Vec::new()
            }
            (KeyCode::Char('m'), KeyModifiers::CONTROL) | (KeyCode::F(2), _) => self.open_models(),
            (KeyCode::Char('l'), KeyModifiers::CONTROL) => vec![Effect::Redraw],
            (KeyCode::Char('i'), KeyModifiers::CONTROL) => self.open_run_inputs(),
            (KeyCode::Char('t'), KeyModifiers::CONTROL) => self
                .thread_id
                .clone()
                .map(|thread_id| {
                    self.overlay = Some(Overlay::Loading(PanelKind::Todos));
                    vec![Effect::LoadTodos(thread_id)]
                })
                .unwrap_or_else(|| {
                    self.push_notice("No thread selected");
                    Vec::new()
                }),
            (KeyCode::Char('g'), KeyModifiers::CONTROL) => self.open_goal(),
            (KeyCode::Up, _) => {
                if !self.composer.vertical(true, self.editor_width.get()) {
                    self.input_history.previous(&mut self.composer);
                }
                Vec::new()
            }
            (KeyCode::Down, _) => {
                if !self.composer.vertical(false, self.editor_width.get()) {
                    self.input_history.next(&mut self.composer);
                }
                Vec::new()
            }
            (KeyCode::BackTab, _) => self.cycle_permission(),
            (KeyCode::Enter, _) if self.input_keys.is_send(key) => self.submit(),
            (KeyCode::Enter, KeyModifiers::CONTROL | KeyModifiers::ALT) => self.queue_follow_up(),
            (KeyCode::Enter, _) => Vec::new(),
            (KeyCode::Backspace, _) => {
                self.composer.backspace();
                Vec::new()
            }
            (KeyCode::Delete, _) => {
                self.composer.delete();
                Vec::new()
            }
            (KeyCode::Left, _) => {
                self.composer.left();
                Vec::new()
            }
            (KeyCode::Right, _) => {
                self.composer.right();
                Vec::new()
            }
            (KeyCode::Home, KeyModifiers::CONTROL) => {
                self.scroll.first();
                Vec::new()
            }
            (KeyCode::End, KeyModifiers::CONTROL) => {
                self.scroll.follow();
                self.unread = 0;
                Vec::new()
            }
            (KeyCode::Home, _) => {
                self.composer.cursor = 0;
                Vec::new()
            }
            (KeyCode::End, _) => {
                self.composer.cursor = self.composer.text.len();
                Vec::new()
            }
            (KeyCode::PageUp, _) => {
                self.scroll.move_up(self.scroll.page_size());
                Vec::new()
            }
            (KeyCode::PageDown, _) => {
                self.scroll.move_down(self.scroll.page_size());
                if self.scroll.is_following() {
                    self.unread = 0;
                }
                Vec::new()
            }
            (KeyCode::Esc, _) => {
                if let Some(run_id) = self.live_run_id().map(ToString::to_string) {
                    self.push_notice("Stopping current task | draft kept");
                    vec![Effect::CancelRun(run_id)]
                } else {
                    Vec::new()
                }
            }
            (KeyCode::Char('?'), _) if self.composer.text.is_empty() => {
                self.help_scroll.first();
                self.overlay = Some(Overlay::Help);
                Vec::new()
            }
            (KeyCode::Char('@'), _) => {
                self.file_results.clear();
                self.overlay = Some(Overlay::Picker(PickerState {
                    kind: PickerKind::Files,
                    query: String::new(),
                    selected: 0,
                }));
                Vec::new()
            }
            (KeyCode::Char('/'), _) if self.composer.text.is_empty() => {
                self.overlay = Some(Overlay::Picker(PickerState {
                    kind: PickerKind::Slash,
                    query: String::new(),
                    selected: 0,
                }));
                vec![Effect::LoadCommands]
            }
            (KeyCode::Char(character), modifiers)
                if !modifiers.contains(KeyModifiers::CONTROL)
                    && !modifiers.contains(KeyModifiers::ALT) =>
            {
                self.composer.insert(character);
                Vec::new()
            }
            _ => Vec::new(),
        }
    }

    pub fn paste(&mut self, text: &str) -> Vec<Effect> {
        let text = text.replace("\r\n", "\n").replace('\r', "\n");
        let text = text
            .chars()
            .filter(|character| !character.is_control() || matches!(character, '\n' | '\t'))
            .collect::<String>();
        match self.overlay.as_mut() {
            None => {
                self.composer.insert_text(&text);
                self.input_history.detach();
            }
            Some(Overlay::Interaction(state)) => state.input.insert_text(&text),
            Some(Overlay::Goal(state)) if state.reviewing => state.feedback.insert_text(&text),
            Some(Overlay::Picker(picker)) => {
                picker
                    .query
                    .push_str(&text.replace(['\r', '\n', '\t'], " "));
                picker.selected = 0;
                if matches!(picker.kind, PickerKind::Files) {
                    return vec![Effect::SearchFiles(picker.query.clone())];
                }
            }
            _ => {}
        }
        Vec::new()
    }

    pub(super) fn submit(&mut self) -> Vec<Effect> {
        self.submit_with_mode("STEER")
    }

    pub(super) fn queue_follow_up(&mut self) -> Vec<Effect> {
        if self.live_run_id().is_none() {
            self.push_notice(tf!(
                "No active task | {} sends a new message",
                "当前没有运行中的任务 | {} 发送新消息",
                self.input_keys.send_key()
            ));
            return Vec::new();
        }
        self.submit_with_mode("QUEUE")
    }

    pub(super) fn submit_with_mode(&mut self, mode: &str) -> Vec<Effect> {
        if self.pending_create.is_some()
            || self.pending_run_input.is_some()
            || self.composer.text.trim().is_empty()
        {
            return Vec::new();
        }
        if self.composer.text.trim() == "/preview" {
            self.push_notice("Usage: /preview relative/path.html or /preview artifact:asset_id");
            return Vec::new();
        }
        if let Some(source) = self.composer.text.trim().strip_prefix("/preview ") {
            let source = source.trim().to_string();
            if !source.is_empty() {
                self.composer.clear();
                self.push_notice("Preparing browser preview...");
                return vec![Effect::Preview(source)];
            }
        }
        if let Some(run_id) = self.live_run_id().map(ToString::to_string) {
            let mode = if self
                .run
                .as_ref()
                .is_some_and(|run| run.execution_spec["kind"].as_str() == Some("CONVERSATION"))
            {
                "QUEUE"
            } else {
                mode
            };
            let input = self.composer.text.clone();
            let request_id = uuid::Uuid::new_v4().to_string();
            self.pending_run_input = Some((request_id.clone(), input.clone(), mode.to_string()));
            self.push_notice("Sending message...");
            return vec![Effect::EnqueueInput {
                request_id,
                run_id,
                input,
                mode: mode.to_string(),
            }];
        }
        let input = self.composer.text.clone();
        let request_id = uuid::Uuid::new_v4().to_string();
        if self.selected_effort != "auto" && (!self.models_ready || self.models_loading) {
            self.push_notice("Wait for model capabilities, or select auto effort with F3");
            return Vec::new();
        }
        self.reconcile_effort();
        self.pending_create = Some((request_id.clone(), input.clone()));
        self.scroll.follow();
        vec![Effect::CreateRun {
            request_id,
            thread_id: self.thread_id.clone(),
            input,
            permission_mode: self.permission_mode.clone(),
            provider: self.selected_provider.clone(),
            model: self.selected_model.clone(),
            reasoning_effort: self.selected_effort.clone(),
            toolsets: self.selected_toolsets.clone(),
        }]
    }

    pub fn submitting_input(&self) -> bool {
        self.pending_run_input.is_some() || self.pending_create.is_some()
    }

    pub fn finish_run_input(&mut self, request_id: &str, result: Result<(), ApiError>) {
        if self
            .pending_run_input
            .as_ref()
            .map(|pending| pending.0.as_str())
            != Some(request_id)
        {
            return;
        }
        let (_, text, mode) = self.pending_run_input.take().unwrap();
        match result {
            Ok(_) => {
                self.input_history.record(&text);
                if self.composer.text == text {
                    self.composer.reset();
                }
                self.push_notice(if mode == "QUEUE" {
                    "Queued | will run after this task completes"
                } else {
                    "Received | waiting to join the current task"
                });
            }
            Err(error) => self.push_notice(tf!(
                "Message not sent | draft kept | {}",
                "消息未发送 | 草稿已保留 | {}",
                error.message
            )),
        }
    }

    pub fn finish_create(&mut self, request_id: &str, accepted: bool) -> bool {
        if self.pending_create.as_ref().map(|item| item.0.as_str()) != Some(request_id) {
            return false;
        }
        let (_, text) = self.pending_create.take().unwrap();
        if accepted {
            self.input_history.record(&text);
        }
        if accepted && self.composer.text == text {
            self.composer.reset();
        }
        true
    }

    pub(super) fn cycle_permission(&mut self) -> Vec<Effect> {
        let next = match self.permission_mode.as_str() {
            "ask" => "accept-edits",
            "accept-edits" => "yolo",
            _ => "ask",
        };
        if next == "yolo" {
            self.overlay = Some(Overlay::ConfirmYolo);
            return Vec::new();
        }
        self.permission_mode = next.to_string();
        self.push_notice(tf!(
            "Permission mode: {}",
            "权限模式：{}",
            super::super::i18n::text(next)
        ));
        self.thread_id
            .clone()
            .map(|thread_id| {
                vec![Effect::SetPermissionMode {
                    thread_id,
                    mode: next.to_string(),
                }]
            })
            .unwrap_or_default()
    }
}
