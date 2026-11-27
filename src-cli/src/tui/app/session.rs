use super::*;

impl App {
    pub fn memory(&self) -> super::super::local::Memory {
        super::super::local::Memory {
            draft: self.composer.text.clone(),
            history: self.input_history.entries.clone(),
            recent_models: self.recent_models.clone(),
            favorite_models: self.favorite_models.clone(),
            model_selection: Some(self.model_selection()),
        }
    }

    pub fn restore_memory(&mut self, memory: super::super::local::Memory, restore_draft: bool) {
        if restore_draft && self.thread_id.is_none() {
            if let Some(selection) = memory.model_selection {
                self.restore_model_selection(selection);
            }
        }
        if restore_draft && !memory.draft.is_empty() {
            let cursor = memory.draft.len();
            self.composer.load(memory.draft, cursor);
            self.push_notice("Draft restored | F1 shortcuts");
        }
        for entry in memory.history {
            self.input_history.record(&entry);
        }
        self.recent_models = memory.recent_models.into_iter().take(12).collect();
        self.favorite_models = memory.favorite_models.into_iter().take(100).collect();
    }

    pub(super) fn copy_answer(&mut self) -> Vec<Effect> {
        let text = self
            .timeline
            .iter()
            .rev()
            .find(|item| item.kind == TimelineKind::Assistant && !item.content.is_empty())
            .map(|item| item.content.clone());
        match text {
            Some(text) => vec![Effect::Copy {
                text,
                label: "Answer",
            }],
            None => {
                self.push_notice("No answer to copy yet");
                Vec::new()
            }
        }
    }

    pub(super) fn copy_turn(&mut self) -> Vec<Effect> {
        let start = self
            .timeline
            .iter()
            .rposition(|item| item.kind == TimelineKind::User)
            .map(|at| at + 1)
            .unwrap_or(0);
        let mut text = String::new();
        for item in self.timeline.iter().skip(start).filter(|item| {
            matches!(
                item.kind,
                TimelineKind::Assistant
                    | TimelineKind::Thinking
                    | TimelineKind::Tool
                    | TimelineKind::Error
            )
        }) {
            text.push_str(&format!("## {}\n\n", item.title));
            if let Some(purpose) = &item.purpose {
                text.push_str(&format!("{purpose}\n\n"));
            }
            if let Some((label, input)) = &item.tool_input {
                text.push_str(&format!("{}: {input}\n\n", super::super::i18n::text(label)));
            }
            text.push_str(&item.content);
            text.push_str("\n\n");
        }
        if text.is_empty() {
            self.push_notice("No output to copy yet");
            Vec::new()
        } else {
            vec![Effect::Copy {
                text,
                label: "Received turn output",
            }]
        }
    }

    pub(super) fn open_history(&mut self) -> Vec<Effect> {
        self.overlay = Some(Overlay::Picker(PickerState {
            kind: PickerKind::InputHistory,
            query: String::new(),
            selected: 0,
        }));
        Vec::new()
    }

    pub fn set_thread(&mut self, thread: ThreadView) {
        if self.thread_id.as_deref() != Some(thread.id.as_str()) {
            self.pending_run_input = None;
        }
        self.thread_id = Some(thread.id.clone());
        self.thread_title = thread.title.clone();
        self.permission_mode = if thread.state.permission_mode.is_empty() {
            "ask".to_string()
        } else {
            thread.state.permission_mode.clone()
        };
        self.selected_provider = thread.provider.clone();
        self.selected_model = thread.model.clone();
        self.selected_effort = thread.reasoning_effort.unwrap_or_else(|| "auto".into());
        self.reconcile_effort();
        self.selected_toolsets = thread.toolsets.clone();
        self.timeline.clear();
        let messages = thread.messages;
        let skip = messages.len().saturating_sub(MAX_TIMELINE_ITEMS);
        for message in messages.into_iter().skip(skip) {
            self.append_archived_message(message);
        }
        self.scroll = TranscriptScroll::default();
        self.unread = 0;
    }

    pub(super) fn append_archived_message(&mut self, message: MessageView) {
        let shown = message.original_input.unwrap_or(message.content);
        if shown.is_empty() && message.reasoning.as_deref().unwrap_or("").is_empty() {
            return;
        }
        match message.role.as_str() {
            "user" => self.timeline.push(TimelineItem::message(
                TimelineKind::User,
                user_title(message.channel.as_deref()),
                shown,
            )),
            "assistant" if message.reasoning_block => self.timeline.push(TimelineItem::message(
                TimelineKind::Thinking,
                "Thinking",
                message.reasoning.unwrap_or(shown),
            )),
            "assistant" => self.timeline.push(TimelineItem::message(
                TimelineKind::Assistant,
                "Harnex",
                shown,
            )),
            "tool" => self.timeline.push(TimelineItem {
                kind: TimelineKind::Tool,
                title: if message.tool_error == Some(true) {
                    "Tool failed".to_string()
                } else {
                    "Tool result".to_string()
                },
                content: shown,
                purpose: None,
                tool_input: None,
                queued: false,
                sequence: 0,
                content_complete: false,
                call_id: None,
                running: false,
                failed: message.tool_error == Some(true),
            }),
            _ => {}
        }
        self.reset_stream_cursor();
        self.prune_timeline();
    }

    pub fn new_thread(&mut self) {
        self.navigation.clear();
        self.pending_create = None;
        self.thread_id = None;
        self.thread_title.clear();
        self.timeline.clear();
        self.run = None;
        self.interactions.clear();
        self.dismissed_interactions.clear();
        self.overlay = None;
        self.permission_mode = "ask".to_string();
        self.pending_run_input = None;
        self.selected_provider = None;
        self.selected_model = None;
        self.selected_effort = "auto".into();
        self.selected_toolsets.clear();
        self.goal = None;
        self.scroll = TranscriptScroll::default();
        self.unread = 0;
        self.reset_stream_cursor();
        self.composer.clear();
    }

    pub fn live_run_id(&self) -> Option<&str> {
        self.run
            .as_ref()
            .filter(|run| run.is_live())
            .map(|run| run.run_id.as_str())
    }

    pub fn thread_label(&self) -> &str {
        if self.thread_title.is_empty() {
            super::super::i18n::text("New thread")
        } else {
            &self.thread_title
        }
    }

    pub fn run_status(&self) -> &str {
        self.run
            .as_ref()
            .map(|run| {
                if run.is_live()
                    && run.executing
                    && matches!(run.status.as_str(), "CREATED" | "QUEUED" | "STARTING")
                {
                    "RUNNING"
                } else {
                    run.status.as_str()
                }
            })
            .unwrap_or("READY")
    }

    pub fn actual_model(&self) -> String {
        if let Some(run) = self.run.as_ref() {
            return [
                run.actual_model.as_deref(),
                run.requested_model.as_deref(),
                run.execution_spec["text"]["model"].as_str(),
            ]
            .into_iter()
            .flatten()
            .find(|model| !model.trim().is_empty())
            .unwrap_or(super::super::i18n::text("Awaiting model"))
            .to_string();
        }
        self.selected_model
            .clone()
            .or_else(|| {
                self.thread_id.as_ref().and_then(|id| {
                    self.threads
                        .iter()
                        .find(|thread| &thread.id == id)
                        .and_then(|thread| thread.model.clone())
                })
            })
            .unwrap_or_else(|| super::super::i18n::text("auto").to_string())
    }

    pub fn usage(&self) -> Option<&UsageView> {
        self.run.as_ref().and_then(|run| run.usage.as_ref())
    }

    pub fn run_rejected(&mut self, message: impl Into<String>) {
        self.timeline.push(TimelineItem::message(
            TimelineKind::Error,
            "Request rejected",
            message.into(),
        ));
    }

    pub fn hydrate_presentation(&mut self, bundle: super::super::api::PresentationBundle) {
        let snapshot = bundle.snapshot;
        let complete_tools = if self
            .run
            .as_ref()
            .is_some_and(|run| run.run_id == snapshot.run.run_id)
        {
            self.timeline
                .iter()
                .filter(|item| item.kind == TimelineKind::Tool && item.content_complete)
                .cloned()
                .collect::<Vec<_>>()
        } else {
            Vec::new()
        };
        let mut thread = bundle.thread;
        let answer_id = snapshot
            .history
            .answer
            .as_ref()
            .map(|answer| &answer.message_id);
        let answer = answer_id
            .and_then(|id| {
                thread
                    .messages
                    .iter()
                    .position(|message| &message.message_id == id)
            })
            .map(|index| thread.messages.remove(index));
        let history = std::mem::take(&mut thread.messages);
        let reading = (self.thread_id.as_deref() == Some(thread.id.as_str()))
            .then(|| (self.scroll.clone(), self.unread, self.model_selection()));
        self.set_thread(thread);
        if let Some((scroll, unread, selection)) = reading {
            self.scroll = scroll;
            self.unread = unread;
            self.restore_model_selection(selection);
        }
        self.run = Some(snapshot.run.clone());
        self.set_interactions(snapshot.interactions);
        if matches!(self.overlay, Some(Overlay::RunInputs(_))) {
            self.set_run_inputs(snapshot.inputs);
        }
        // Captured process rows are history, not new events: do not let them
        // change run status or clear the active reply's streaming marker.
        let mut process = Vec::new();
        for message in snapshot.live.messages {
            let seq = message["seq"].as_u64().unwrap_or(0);
            let anchor = string_field(&message, "afterMessageId");
            for (key, kind, title) in [
                ("thinking", TimelineKind::Thinking, "Thinking"),
                ("text", TimelineKind::Assistant, "Harnex"),
            ] {
                if let Some(content) = message[key].as_str().filter(|content| !content.is_empty()) {
                    process.push((
                        seq,
                        anchor.clone(),
                        TimelineItem::message(kind, title, content),
                    ));
                }
            }
        }
        for tool in snapshot.live.tools {
            if tool["subagentConversationId"]
                .as_str()
                .is_some_and(|id| !id.is_empty())
            {
                continue;
            }
            let state = tool["state"].as_str().unwrap_or("COMPLETED");
            let pending = matches!(state, "RUNNING" | "QUEUED");
            let seq = tool["seq"].as_u64().unwrap_or(0);
            let id = string_field(&tool, "id");
            let complete = complete_tools
                .iter()
                .find(|item| item.sequence == seq && item.call_id == id);
            process.push((
                seq,
                string_field(&tool, "afterMessageId"),
                TimelineItem {
                    kind: TimelineKind::Tool,
                    title: tool["name"].as_str().unwrap_or("tool").into(),
                    purpose: string_field(&tool, "purpose")
                        .or_else(|| complete.and_then(|item| item.purpose.clone())),
                    tool_input: complete
                        .and_then(|item| item.tool_input.clone())
                        .or_else(|| tool_input(&tool)),
                    content: complete
                        .map(|item| item.content.clone())
                        .unwrap_or_else(|| {
                            tool["content"]
                                .as_str()
                                .or_else(|| tool["summary"].as_str())
                                .unwrap_or("")
                                .into()
                        }),
                    call_id: id,
                    sequence: seq,
                    content_complete: complete.is_some(),
                    queued: state == "QUEUED" && snapshot.run.is_live(),
                    running: state == "RUNNING" && snapshot.run.executing,
                    failed: state == "FAILED" || pending && !snapshot.run.is_live(),
                },
            ));
        }
        process.sort_by_key(|(seq, _, _)| *seq);
        for message in history {
            let id = message.message_id.clone();
            self.append_archived_message(message);
            let mut index = 0;
            while index < process.len() {
                if !id.is_empty() && process[index].1.as_deref() == Some(id.as_str()) {
                    self.timeline.push(process.remove(index).2);
                } else {
                    index += 1;
                }
            }
        }
        self.timeline
            .extend(process.into_iter().map(|(_, _, item)| item));
        if let Some(answer) = answer {
            self.append_archived_message(answer);
        }
        for (content, kind, title) in [
            (snapshot.live.thinking, TimelineKind::Thinking, "Thinking"),
            (snapshot.live.text, TimelineKind::Assistant, "Harnex"),
        ] {
            if !content.is_empty() {
                let mut item = TimelineItem::message(kind, title, content);
                item.running = snapshot.run.executing && snapshot.run.is_live();
                self.timeline.push(item);
            }
        }
        self.prune_timeline();
        self.stream_run_id = Some(snapshot.run.run_id);
        self.stream_epoch = snapshot.cursor.stream_epoch;
        self.last_applied_stream_seq = snapshot.cursor.projection_seq;
    }
}
