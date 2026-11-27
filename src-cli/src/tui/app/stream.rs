use super::*;

impl App {
    pub fn apply_stream(&mut self, event: StreamEvent) -> StreamDirective {
        if let Some(run_id) = event.run_id.as_deref() {
            if self.run.as_ref().is_some_and(|run| run.run_id != run_id) {
                return StreamDirective::default();
            }
        }
        if let Some(thread_id) = event.thread_id.as_deref() {
            if self.thread_id.as_deref().is_some_and(|id| id != thread_id) {
                return StreamDirective::default();
            }
        }
        if event.seq > 0 {
            let event_run_id = event
                .run_id
                .clone()
                .or_else(|| self.run.as_ref().map(|run| run.run_id.clone()))
                .unwrap_or_default();
            let same_stream = self.stream_run_id.as_deref() == Some(event_run_id.as_str())
                && self.stream_epoch == event.stream_epoch;
            if same_stream && event.seq <= self.last_applied_stream_seq {
                return StreamDirective::default();
            }
            if !same_stream {
                self.stream_run_id = Some(event_run_id);
                self.stream_epoch = event.stream_epoch;
                self.last_applied_stream_seq = 0;
            }
            self.last_applied_stream_seq = event.seq;
        }
        if let Some(run) = self.run.as_mut() {
            run.last_seq = run.last_seq.max(event.seq);
        }
        let mut directive = StreamDirective::default();
        // Ordinary runs need not emit run_started. Actual model/tool activity
        // also advances a captured admission snapshot out of QUEUED.
        if matches!(
            event.kind.as_str(),
            "message_start"
                | "text_delta"
                | "thinking_start"
                | "thinking_delta"
                | "tool_use_queued"
                | "tool_use_start"
                | "tool_use_end"
        ) {
            if self.run.as_ref().is_some_and(|run| !run.is_live()) {
                return directive;
            }
            self.mark_run_executing();
        }
        match event.kind.as_str() {
            "run_started" => {
                if let Some(run) = self.run.as_mut() {
                    if run.is_live() {
                        run.status = "RUNNING".to_string();
                        run.executing = true;
                    }
                }
            }
            "message_start" => {
                self.finish_model_items();
                if let Some(run) = self.run.as_mut() {
                    run.actual_provider =
                        string_field(&event.data, "provider").or(run.actual_provider.take());
                    run.actual_model =
                        string_field(&event.data, "model").or(run.actual_model.take());
                }
            }
            "text_delta" => {
                let text = event.data.get("text").and_then(Value::as_str).unwrap_or("");
                if text.is_empty() {
                    return directive;
                }
                for item in &mut self.timeline {
                    if item.kind == TimelineKind::Thinking {
                        item.running = false;
                    }
                }
                if let Some(item) = self
                    .timeline
                    .last_mut()
                    .filter(|item| item.kind == TimelineKind::Assistant && item.running)
                {
                    item.content.push_str(text);
                } else {
                    let mut item = TimelineItem::message(TimelineKind::Assistant, "Harnex", text);
                    item.running = true;
                    self.timeline.push(item);
                }
                self.on_new_content();
            }
            "thinking_start" => {
                self.finish_model_items();
                let mut item = TimelineItem::message(TimelineKind::Thinking, "Thinking", "");
                item.running = true;
                self.timeline.push(item);
                self.on_new_content();
            }
            "thinking_delta" => {
                let text = event.data.get("text").and_then(Value::as_str).unwrap_or("");
                if let Some(item) = self
                    .timeline
                    .iter_mut()
                    .rev()
                    .find(|item| item.kind == TimelineKind::Thinking && item.running)
                {
                    item.content.push_str(text);
                } else if !text.is_empty() {
                    self.finish_model_items();
                    let mut item = TimelineItem::message(TimelineKind::Thinking, "Thinking", text);
                    item.running = true;
                    self.timeline.push(item);
                    self.on_new_content();
                }
            }
            "thinking_end" => {
                if let Some(item) = self
                    .timeline
                    .iter_mut()
                    .rev()
                    .find(|item| item.kind == TimelineKind::Thinking && item.running)
                {
                    item.running = false;
                }
            }
            "message_end" => self.finish_model_items(),
            "tool_use_queued" | "tool_use_start" => {
                // AgentLoop consumes provider message_end internally. Tool
                // admission is also a reliable boundary for the preceding reply.
                self.finish_model_items();
                let queued = event.kind == "tool_use_queued";
                let name = event
                    .data
                    .get("name")
                    .or_else(|| event.data.get("toolName"))
                    .and_then(Value::as_str)
                    .unwrap_or("tool");
                let call_id = event
                    .data
                    .get("id")
                    .or_else(|| event.data.get("callId"))
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty())
                    .map(ToString::to_string);
                let input = tool_input(&event.data);
                let purpose =
                    string_field(&event.data, "purpose").filter(|value| !value.is_empty());
                if !queued {
                    if let Some(item) = self.timeline.iter_mut().find(|item| {
                        item.kind == TimelineKind::Tool
                            && item.queued
                            && call_id.is_some()
                            && item.call_id == call_id
                    }) {
                        item.queued = false;
                        item.running = true;
                        if input.is_some() {
                            item.tool_input = input;
                        }
                        if purpose.is_some() {
                            item.purpose = purpose;
                        }
                        return directive;
                    }
                }
                self.timeline.push(TimelineItem {
                    kind: TimelineKind::Tool,
                    title: name.to_string(),
                    content: String::new(),
                    purpose,
                    tool_input: input,
                    queued,
                    sequence: event.seq,
                    content_complete: false,
                    call_id,
                    running: !queued,
                    failed: false,
                });
                self.on_new_content();
            }
            "tool_use_end" => {
                self.finish_model_items();
                let call_id = event
                    .data
                    .get("id")
                    .or_else(|| event.data.get("callId"))
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty());
                let name = event
                    .data
                    .get("name")
                    .or_else(|| event.data.get("toolName"))
                    .and_then(Value::as_str);
                if let Some(item) = self.timeline.iter_mut().find(|item| {
                    item.kind == TimelineKind::Tool
                        && (item.running || item.queued)
                        && if call_id.is_some() {
                            item.call_id.as_deref() == call_id
                        } else {
                            name.is_none() || Some(item.title.as_str()) == name
                        }
                }) {
                    item.running = false;
                    item.queued = false;
                    item.content_complete =
                        event.data.get("content").and_then(Value::as_str).is_some();
                    item.failed = event
                        .data
                        .get("error")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let result = event
                        .data
                        .get("content")
                        .or_else(|| event.data.get("summary"))
                        .or_else(|| event.data.get("output"))
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    if !result.is_empty() {
                        item.content = result.to_string();
                    }
                }
            }
            "approval_required" | "plan_review" | "user_question" => {
                directive.refresh_interactions = true;
                self.timeline.push(TimelineItem::message(
                    TimelineKind::Warning,
                    "Waiting for you",
                    match event.kind.as_str() {
                        "approval_required" => "A tool needs approval",
                        "plan_review" => "A plan is ready for review",
                        _ => "Harnex has a question",
                    },
                ));
                self.on_new_content();
            }
            "interactions_superseded" => {
                self.set_interactions(Vec::new());
                directive.refresh_interactions = true;
            }
            kind if kind.starts_with("run_input_") => {
                directive.refresh_inputs = true;
            }
            "goal_continue"
            | "goal_step_started"
            | "goal_step_completed"
            | "goal_review_required" => {
                directive.refresh_goal = true;
            }
            "command_result" | "notice" => {
                let content = event
                    .data
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                if !content.is_empty() {
                    self.timeline.push(TimelineItem::message(
                        TimelineKind::Notice,
                        "Notice",
                        content,
                    ));
                    self.on_new_content();
                }
            }
            "warning" => {
                let content = event
                    .data
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("Runtime warning");
                self.timeline.push(TimelineItem::message(
                    TimelineKind::Warning,
                    "Warning",
                    content,
                ));
                self.on_new_content();
            }
            "usage" => {
                if let Some(run) = self.run.as_mut() {
                    if let Ok(usage) = serde_json::from_value::<UsageView>(event.data.clone()) {
                        run.usage
                            .get_or_insert_with(UsageView::default)
                            .accumulate(&usage);
                    }
                    let root_usage = event.data["subagentThreadId"]
                        .as_str()
                        .unwrap_or("")
                        .is_empty()
                        && event.data["subagentConversationId"]
                            .as_str()
                            .unwrap_or("")
                            .is_empty()
                        && matches!(
                            event.data["kind"].as_str(),
                            None | Some("" | "task" | "model")
                        );
                    if root_usage {
                        run.actual_provider =
                            string_field(&event.data, "provider").or(run.actual_provider.clone());
                        run.actual_model =
                            string_field(&event.data, "model").or(run.actual_model.clone());
                    }
                }
            }
            "error" => {
                let content = event
                    .data
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("Run failed");
                self.timeline
                    .push(TimelineItem::message(TimelineKind::Error, "Error", content));
                // Error frames describe the step; root completion is owned by the final done frame.
                self.on_new_content();
            }
            "goal_state_changed" | "goal_review_invalidated" => {
                directive.refresh_interactions = true;
                directive.refresh_goal = true;
                if let Some(run) = self.run.as_mut() {
                    run.status =
                        string_field(&event.data, "status").unwrap_or_else(|| run.status.clone());
                    run.executing = matches!(run.status.as_str(), "RUNNING" | "PAUSE_REQUESTED");
                }
                if self.run.as_ref().is_some_and(|run| !run.executing) {
                    self.finish_model_items();
                }
                if let Some(reason) = event.data["reason"].as_str() {
                    self.timeline.push(TimelineItem::message(
                        TimelineKind::Warning,
                        "Goal",
                        reason,
                    ));
                }
                self.on_new_content();
            }
            "done" => {
                directive.refresh_interactions = true;
                if event.data["status"].as_str() == Some("INCOMPLETE") {
                    let detail = event.data["result"]["detail"].as_str().unwrap_or(
                        "Provide the required input or adjust the step limit to continue.",
                    );
                    self.timeline.push(TimelineItem::message(
                        TimelineKind::Warning,
                        "Run incomplete",
                        detail,
                    ));
                }
                if let Some(run) = self.run.as_mut() {
                    run.status = string_field(&event.data, "status")
                        .unwrap_or_else(|| "COMPLETED".to_string());
                    run.executing = false;
                    if let Some(usage) = run.usage.as_mut() {
                        usage.complete = event.data["execution"]["usageComplete"]
                            .as_bool()
                            .unwrap_or(false);
                    }
                }
                directive.terminal = true;
                self.finish_running_items();
            }
            "cancelled" => {
                if let Some(run) = self.run.as_mut() {
                    run.status = "CANCELLED".to_string();
                    run.executing = false;
                }
                directive.terminal = true;
                self.finish_running_items();
            }
            _ => {}
        }
        self.prune_timeline();
        directive
    }

    pub fn reset_stream_cursor(&mut self) {
        self.stream_run_id = None;
        self.stream_epoch = None;
        self.last_applied_stream_seq = 0;
    }

    pub(super) fn prune_timeline(&mut self) {
        if self.timeline.len() > MAX_TIMELINE_ITEMS {
            let drop_count = self.timeline.len() - MAX_TIMELINE_ITEMS;
            self.timeline.drain(..drop_count);
        }
    }

    pub(super) fn finish_running_items(&mut self) {
        for item in &mut self.timeline {
            item.running = false;
            item.queued = false;
        }
    }

    pub(super) fn finish_model_items(&mut self) {
        for item in &mut self.timeline {
            if matches!(item.kind, TimelineKind::Assistant | TimelineKind::Thinking) {
                item.running = false;
            }
        }
    }

    pub(super) fn mark_run_executing(&mut self) {
        if let Some(run) = self.run.as_mut().filter(|run| run.is_live()) {
            if matches!(
                run.status.as_str(),
                "CREATED" | "QUEUED" | "STARTING" | "WAITING_RETRY"
            ) {
                run.status = "RUNNING".into();
            }
            if matches!(run.status.as_str(), "RUNNING" | "PAUSE_REQUESTED") {
                run.executing = true;
            }
        }
    }

    pub(super) fn on_new_content(&mut self) {
        if self.scroll.is_following() {
            self.unread = 0;
        } else {
            self.unread += 1;
        }
    }
}
