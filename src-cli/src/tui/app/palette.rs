use super::*;

impl App {
    pub fn command_reason(&self, id: &str) -> Option<&'static str> {
        if matches!(id, "new" | "threads") {
            if self.submitting_input() {
                return Some("Wait for the message to be accepted");
            }
            if self.live_run_id().is_some() {
                return Some("Stop the current task before switching conversations");
            }
        }
        if matches!(id, "snapshots" | "goal" | "todos") && self.thread_id.is_none() {
            return Some("Send a message or select a conversation first");
        }
        if id == "export" && self.thread_id.is_none() {
            return Some("Send a message or select a conversation first");
        }
        if matches!(id, "task" | "changes" | "inputs") && self.run.is_none() {
            return Some("No task in this conversation yet");
        }
        if id == "interactions" && self.interactions.is_empty() {
            return Some("No pending interactions");
        }
        if matches!(id, "stop" | "input") && self.live_run_id().is_none() {
            return Some("No task is running");
        }
        if id == "input" && self.composer.text.trim().is_empty() {
            return Some("Write a draft before queuing it");
        }
        None
    }

    pub(super) fn command_entries(
        &self,
        group: Option<CommandGroup>,
        query: &str,
    ) -> Vec<(String, String)> {
        use CommandGroup::{Conversation, Display, Task};
        [
            ("new", "New thread", None),
            ("threads", "Switch thread", None),
            ("conversation", "Current conversation", None),
            ("task", "Current task", None),
            ("display", "Settings", None),
            ("help", "Keyboard help", None),
            ("quit", "Exit terminal (keep draft)", None),
            ("clear-input", "Clear draft (undo available)", None),
            ("history", "Search input history", None),
            ("preview-input", "Preview full draft", None),
            ("edit-input", "Edit draft in external editor", None),
            ("copy", "Copy last answer", None),
            ("models", "Conversation model", Some(Conversation)),
            ("effort", "Reasoning effort", Some(Conversation)),
            ("mode", "Permission mode", Some(Conversation)),
            ("toolsets", "Choose toolset preset", Some(Conversation)),
            ("skills", "Insert a skill reference", Some(Conversation)),
            (
                "snapshots",
                "Restore points and branches",
                Some(Conversation),
            ),
            ("goal", "Goal status and controls", Some(Conversation)),
            ("todos", "Todo progress", Some(Conversation)),
            ("context", "Workspace and run context", Some(Conversation)),
            (
                "export",
                "Export conversation messages to Markdown",
                Some(Conversation),
            ),
            ("inputs", "Pending messages", Some(Task)),
            (
                "input",
                "Send draft after the current task completes",
                Some(Task),
            ),
            ("changes", "This run's changes", Some(Task)),
            (
                "interactions",
                "Pending approvals and questions",
                Some(Task),
            ),
            ("stop", "Stop current task", Some(Task)),
            (
                "copy-turn",
                "Copy received turn output (including tools)",
                Some(Task),
            ),
            ("language", "Language / 语言", Some(Display)),
            ("theme", "Theme", Some(Display)),
            ("input-keys", "Newline and send keys", Some(Display)),
            ("details", "Toggle Thinking details", Some(Display)),
            ("rail", "Toggle wide-screen context rail", Some(Display)),
            (
                "rail-auto",
                "Restore responsive context rail",
                Some(Display),
            ),
        ]
        .into_iter()
        .filter(|(_, _, scope)| {
            group.map_or(!query.is_empty() || scope.is_none(), |group| {
                *scope == Some(group)
            })
        })
        .filter(|(id, _, _)| {
            self.agent_available
                || ![
                    "mode",
                    "toolsets",
                    "skills",
                    "snapshots",
                    "goal",
                    "todos",
                    "changes",
                    "interactions",
                ]
                .contains(id)
        })
        .filter(|(id, label, _)| {
            query.is_empty()
                || format!(
                    "{id} {label} {} {}",
                    super::super::i18n::text(label),
                    if *id == "display" {
                        "settings preferences 设置 界面设置"
                    } else if *id == "effort" {
                        "reasoning thinking 推理 强度"
                    } else if *id == "input-keys" {
                        "keyboard shortcuts newline send 换行 发送 快捷键"
                    } else {
                        ""
                    }
                )
                .to_lowercase()
                .contains(query)
        })
        .map(|(id, label, scope)| {
            let label = super::super::i18n::text(label);
            let label = if group.is_none() && !query.is_empty() {
                scope
                    .map(|group| format!("{} > {label}", super::super::i18n::text(group.title())))
                    .unwrap_or_else(|| label.to_string())
            } else {
                label.to_string()
            };
            (id.to_string(), label)
        })
        .collect()
    }

    pub(super) fn handle_picker_key(
        &mut self,
        picker: &mut PickerState,
        key: KeyEvent,
    ) -> Vec<Effect> {
        let count = self.picker_entries(picker).len();
        if matches!(picker.kind, PickerKind::Models)
            && key.code == KeyCode::Char('f')
            && key.modifiers == KeyModifiers::CONTROL
        {
            if let Some((id, _)) = self.picker_entries(picker).get(picker.selected).cloned() {
                if self.favorite_models.contains(&id) {
                    self.favorite_models.retain(|item| item != &id);
                } else {
                    self.favorite_models.push(id.clone());
                }
                picker.selected = self
                    .picker_entries(picker)
                    .iter()
                    .position(|(entry, _)| entry == &id)
                    .unwrap_or(0);
            }
            self.overlay = Some(Overlay::Picker(picker.clone()));
            return Vec::new();
        }
        match key.code {
            KeyCode::Esc => Vec::new(),
            KeyCode::Up => {
                picker.selected = picker.selected.saturating_sub(1);
                self.overlay = Some(Overlay::Picker(picker.clone()));
                Vec::new()
            }
            KeyCode::Down => {
                picker.selected = (picker.selected + 1).min(count.saturating_sub(1));
                self.overlay = Some(Overlay::Picker(picker.clone()));
                Vec::new()
            }
            KeyCode::Backspace => {
                picker.query.pop();
                picker.selected = 0;
                self.overlay = Some(Overlay::Picker(picker.clone()));
                if matches!(picker.kind, PickerKind::Files) && !picker.query.is_empty() {
                    vec![Effect::SearchFiles(picker.query.clone())]
                } else {
                    if picker.query.is_empty() {
                        self.file_results.clear();
                    }
                    Vec::new()
                }
            }
            KeyCode::Char(character) if !key.modifiers.contains(KeyModifiers::CONTROL) => {
                picker.query.push(character);
                picker.selected = 0;
                self.overlay = Some(Overlay::Picker(picker.clone()));
                if matches!(picker.kind, PickerKind::Files) {
                    vec![Effect::SearchFiles(picker.query.clone())]
                } else {
                    Vec::new()
                }
            }
            KeyCode::Enter => self.activate_picker(picker),
            _ => {
                self.overlay = Some(Overlay::Picker(picker.clone()));
                Vec::new()
            }
        }
    }

    pub fn picker_entries(&self, picker: &PickerState) -> Vec<(String, String)> {
        let query = picker.query.to_lowercase();
        match picker.kind {
            PickerKind::InputHistory => self
                .input_history
                .entries
                .iter()
                .enumerate()
                .rev()
                .filter(|(_, text)| query.is_empty() || text.to_lowercase().contains(&query))
                .map(|(index, text)| (index.to_string(), text.replace(['\n', '\r'], " ↵ ")))
                .collect(),
            PickerKind::Themes => [
                ("auto", "Follow terminal background"),
                ("dark", "Dark"),
                ("light", "Light"),
                ("ansi", "ANSI compatibility"),
            ]
            .into_iter()
            .filter(|(id, label)| {
                query.is_empty()
                    || format!("{id} {label} {}", super::super::i18n::text(label))
                        .to_lowercase()
                        .contains(&query)
            })
            .map(|(id, label)| (id.to_string(), super::super::i18n::text(label).to_string()))
            .collect(),
            PickerKind::Language => [
                (
                    "auto",
                    super::super::i18n::text("System default / 跟随系统"),
                ),
                ("zh-CN", "简体中文"),
                ("en", "English"),
            ]
            .into_iter()
            .filter(|(id, label)| {
                query.is_empty()
                    || format!("{id} {label} {}", super::super::i18n::text(label))
                        .to_lowercase()
                        .contains(&query)
            })
            .map(|(id, label)| (id.to_string(), label.to_string()))
            .collect(),
            PickerKind::Commands => self.command_entries(None, &query),
            PickerKind::CommandGroup(group) => self.command_entries(Some(group), &query),
            PickerKind::Permissions => [
                ("ask", super::super::i18n::text("Ask before tool actions")),
                ("accept-edits", super::super::i18n::text("Allow file edits")),
                ("yolo", super::super::i18n::text("Full access")),
            ]
            .into_iter()
            .filter(|(id, label)| {
                query.is_empty() || format!("{id} {label}").to_lowercase().contains(&query)
            })
            .map(|(id, label)| (id.to_string(), label.to_string()))
            .collect(),
            PickerKind::Threads => self
                .threads
                .iter()
                .filter(|thread| {
                    query.is_empty()
                        || thread.title.to_lowercase().contains(&query)
                        || thread.id.to_lowercase().contains(&query)
                })
                .map(|thread| (thread.id.clone(), thread.title.clone()))
                .collect(),
            PickerKind::Files => self
                .file_results
                .iter()
                .filter(|file| {
                    query.is_empty()
                        || file.path.to_lowercase().contains(&query)
                        || file.name.to_lowercase().contains(&query)
                })
                .map(|file| {
                    (
                        file.path.clone(),
                        file.snippet.clone().unwrap_or_else(|| file.name.clone()),
                    )
                })
                .collect(),
            PickerKind::InputKeys => InputKeys::ALL
                .into_iter()
                .map(|mode| {
                    (
                        mode.id().to_string(),
                        super::super::i18n::text(mode.label()).to_string(),
                    )
                })
                .filter(|(id, label)| {
                    query.is_empty() || format!("{id} {label}").to_lowercase().contains(&query)
                })
                .collect(),
            PickerKind::Efforts => {
                let mut efforts = vec![(
                    "auto".to_string(),
                    super::super::i18n::text("Auto (provider default)").to_string(),
                )];
                if self.models_ready && !self.models_loading {
                    efforts.extend(
                        self.effort_choices()
                            .into_iter()
                            .map(|effort| (effort.clone(), effort)),
                    );
                }
                efforts
                    .into_iter()
                    .filter(|(id, label)| {
                        query.is_empty() || format!("{id} {label}").to_lowercase().contains(&query)
                    })
                    .collect()
            }
            PickerKind::Models => {
                let mut models = self
                    .models
                    .iter()
                    .filter(|model| {
                        query.is_empty()
                            || model.label.to_lowercase().contains(&query)
                            || model.model.to_lowercase().contains(&query)
                            || model.provider_label.to_lowercase().contains(&query)
                    })
                    .map(|model| {
                        let detail = model
                            .description
                            .as_deref()
                            .map(|description| format!(" | {}", truncate(description, 42)))
                            .unwrap_or_default();
                        let id = format!("{}:{}", model.provider, model.model);
                        let badge = if self.favorite_models.contains(&id) {
                            super::super::i18n::text("[favorite] ")
                        } else if self.recent_models.contains(&id) {
                            super::super::i18n::text("[recent] ")
                        } else {
                            ""
                        };
                        (
                            id,
                            format!("{badge}{} | {}{detail}", model.label, model.provider_label),
                        )
                    })
                    .collect::<Vec<_>>();
                models.sort_by_key(|(id, _)| {
                    (
                        !self.favorite_models.contains(id),
                        self.recent_models
                            .iter()
                            .position(|entry| entry == id)
                            .unwrap_or(usize::MAX),
                    )
                });
                models
            }
            PickerKind::Skills => self
                .skills
                .iter()
                .filter(|skill| {
                    skill.enabled
                        && skill.effective
                        && (query.is_empty()
                            || skill.name.to_lowercase().contains(&query)
                            || skill.description.to_lowercase().contains(&query))
                })
                .map(|skill| {
                    (
                        skill.name.clone(),
                        format!("{} | {}", skill.description, skill.source),
                    )
                })
                .collect(),
            PickerKind::Toolsets => self
                .toolsets
                .iter()
                .filter(|toolset| query.is_empty() || toolset.name.to_lowercase().contains(&query))
                .map(|toolset| {
                    (
                        toolset.name.clone(),
                        tf!(
                            "{} tools | {}",
                            "{} 个工具 | {}",
                            toolset.tools.len(),
                            toolset
                                .tools
                                .iter()
                                .take(4)
                                .cloned()
                                .collect::<Vec<_>>()
                                .join(", ")
                        ),
                    )
                })
                .collect(),
            PickerKind::Slash => self
                .commands
                .iter()
                .filter(|command| {
                    query.is_empty()
                        || command.name.to_lowercase().contains(&query)
                        || format!("{} {}", command.description, command_description(command))
                            .to_lowercase()
                            .contains(&query)
                })
                .map(|command| {
                    (
                        command.name.clone(),
                        format!(
                            "{}  {}",
                            super::super::i18n::text(&command.arg_hint),
                            command_description(command)
                        ),
                    )
                })
                .collect(),
        }
    }

    pub(super) fn activate_picker(&mut self, picker: &PickerState) -> Vec<Effect> {
        let Some((id, _)) = self.picker_entries(picker).get(picker.selected).cloned() else {
            self.overlay = Some(Overlay::Picker(picker.clone()));
            return Vec::new();
        };
        match picker.kind {
            PickerKind::InputKeys => {
                let mode = InputKeys::parse(&id).expect("known input key preset");
                self.input_keys = mode;
                self.back();
                vec![Effect::SetInputKeys(mode)]
            }
            PickerKind::Efforts => {
                if id != "auto" {
                    let Some(model) = self.selected_catalog_model().cloned() else {
                        return Vec::new();
                    };
                    // An explicit level belongs to one exact provider/model capability contract.
                    self.selected_provider = Some(model.provider);
                    self.selected_model = Some(model.model);
                }
                self.selected_effort = id;
                self.close_navigation();
                self.push_notice(tf!(
                    "Effort for next task: {}",
                    "下次任务推理强度：{}",
                    self.selected_effort
                ));
                Vec::new()
            }
            PickerKind::InputHistory => {
                if let Some(text) = id
                    .parse::<usize>()
                    .ok()
                    .and_then(|index| self.input_history.entries.get(index))
                    .cloned()
                {
                    self.composer.replace(text);
                    self.input_history.detach();
                    self.close_navigation();
                    self.push_notice(tf!(
                        "History restored to draft | {} sends",
                        "历史输入已回填草稿 | 另按 {} 发送",
                        self.input_keys.send_key()
                    ));
                }
                Vec::new()
            }
            PickerKind::Themes => {
                self.back();
                vec![Effect::SetTheme(id)]
            }
            PickerKind::Language => {
                self.back();
                vec![Effect::SetLanguage(
                    super::super::i18n::Language::parse(&id).expect("known language choice"),
                )]
            }
            PickerKind::Permissions => {
                if id == "yolo" {
                    self.navigation.push(Overlay::Picker(picker.clone()));
                    self.overlay = Some(Overlay::ConfirmYolo);
                    Vec::new()
                } else {
                    self.permission_mode = id.clone();
                    self.back();
                    self.push_notice(tf!(
                        "Permission mode: {}",
                        "权限模式：{}",
                        super::super::i18n::text(&id)
                    ));
                    self.thread_id
                        .clone()
                        .map(|thread_id| {
                            vec![Effect::SetPermissionMode {
                                thread_id,
                                mode: id,
                            }]
                        })
                        .unwrap_or_default()
                }
            }
            PickerKind::Threads => {
                if let Some(reason) = self.command_reason("threads") {
                    self.overlay = Some(Overlay::Picker(picker.clone()));
                    self.push_notice(reason);
                    return Vec::new();
                }
                self.navigation.push(Overlay::Picker(picker.clone()));
                self.overlay = Some(Overlay::Loading(PanelKind::Thread));
                vec![Effect::LoadThread(id)]
            }
            PickerKind::Models => {
                if let Some((provider, model)) = id.split_once(':') {
                    self.choose_model(provider.into(), model.into(), true);
                }
                self.back();
                Vec::new()
            }
            PickerKind::Toolsets => {
                self.selected_toolsets = vec![id.clone()];
                self.push_notice(tf!("Toolset selected: {id}", "已选择工具集：{id}"));
                self.back();
                Vec::new()
            }
            PickerKind::Files | PickerKind::Skills | PickerKind::Slash => {
                let text = match picker.kind {
                    PickerKind::Files => format!("@{id} "),
                    PickerKind::Skills => format!("/skill {id} "),
                    _ => format!("/{id} "),
                };
                for character in text.chars() {
                    self.composer.insert(character);
                }
                self.close_navigation();
                Vec::new()
            }
            PickerKind::Commands | PickerKind::CommandGroup(_) => {
                self.overlay = Some(Overlay::Picker(picker.clone()));
                if let Some(reason) = self.command_reason(&id) {
                    self.push_notice(reason);
                    return Vec::new();
                }
                match id.as_str() {
                    "quit" => self.request_quit(),
                    "clear-input" => {
                        self.close_navigation();
                        self.clear_draft();
                        Vec::new()
                    }
                    "history" => self.open_history(),
                    "preview-input" => {
                        self.close_navigation();
                        self.preview_draft();
                        Vec::new()
                    }
                    "edit-input" => {
                        self.close_navigation();
                        vec![Effect::EditDraft]
                    }
                    "copy" => {
                        self.close_navigation();
                        self.copy_answer()
                    }
                    "copy-turn" => {
                        self.close_navigation();
                        self.copy_turn()
                    }
                    "export" => vec![Effect::ExportConversation {
                        thread_id: self.thread_id.clone().unwrap(),
                        title: self.thread_title.clone(),
                    }],
                    "conversation" | "task" | "display" => {
                        let group = match id.as_str() {
                            "conversation" => CommandGroup::Conversation,
                            "task" => CommandGroup::Task,
                            _ => CommandGroup::Display,
                        };
                        self.child_picker(picker, PickerKind::CommandGroup(group));
                        Vec::new()
                    }
                    "new" => {
                        self.new_thread();
                        Vec::new()
                    }
                    "threads" => {
                        self.child_picker(picker, PickerKind::Threads);
                        vec![Effect::LoadThreads]
                    }
                    "language" => {
                        self.child_picker(picker, PickerKind::Language);
                        Vec::new()
                    }
                    "theme" => {
                        self.child_picker(picker, PickerKind::Themes);
                        Vec::new()
                    }
                    "input-keys" => {
                        self.child_picker(picker, PickerKind::InputKeys);
                        Vec::new()
                    }
                    "models" => {
                        self.models_loading = true;
                        self.child_picker(picker, PickerKind::Models);
                        vec![Effect::LoadModels]
                    }
                    "effort" => self.open_efforts(),
                    "mode" => {
                        self.child_picker(picker, PickerKind::Permissions);
                        Vec::new()
                    }
                    "toolsets" => {
                        self.child_picker(picker, PickerKind::Toolsets);
                        vec![Effect::LoadToolsets]
                    }
                    "skills" => {
                        self.child_picker(picker, PickerKind::Skills);
                        vec![Effect::LoadSkills]
                    }
                    "changes" | "inputs" | "snapshots" | "goal" | "todos" => {
                        self.navigation.push(Overlay::Picker(picker.clone()));
                        match id.as_str() {
                            "changes" => self.open_changes(),
                            "inputs" => self.open_run_inputs(),
                            "goal" => self.open_goal(),
                            "snapshots" => {
                                self.overlay = Some(Overlay::Loading(PanelKind::Snapshots));
                                vec![Effect::LoadSnapshots(self.thread_id.clone().unwrap())]
                            }
                            _ => {
                                self.overlay = Some(Overlay::Loading(PanelKind::Todos));
                                vec![Effect::LoadTodos(self.thread_id.clone().unwrap())]
                            }
                        }
                    }
                    "interactions" => {
                        self.navigation.push(Overlay::Picker(picker.clone()));
                        self.overlay = Some(Overlay::Interaction(InteractionState {
                            scroll: 0,
                            interaction: self.interactions[0].clone(),
                            input: Composer::default(),
                            rejecting: false,
                        }));
                        Vec::new()
                    }
                    "input" => self.queue_follow_up(),
                    "stop" => vec![Effect::CancelRun(self.live_run_id().unwrap().to_string())],
                    "context" => {
                        self.navigation.push(Overlay::Picker(picker.clone()));
                        self.overlay = Some(Overlay::Context);
                        Vec::new()
                    }
                    "details" => {
                        self.show_thinking = !self.show_thinking;
                        Vec::new()
                    }
                    "rail" => {
                        self.toggle_rail();
                        Vec::new()
                    }
                    "rail-auto" => {
                        self.auto_rail();
                        Vec::new()
                    }
                    "help" => {
                        self.navigation.push(Overlay::Picker(picker.clone()));
                        self.help_scroll.first();
                        self.overlay = Some(Overlay::Help);
                        Vec::new()
                    }
                    _ => Vec::new(),
                }
            }
        }
    }

    pub fn set_skills(&mut self, skills: Vec<SkillView>) {
        self.skills = skills;
    }

    pub fn set_file_results(&mut self, query: &str, results: Vec<FileSearchHit>) {
        if let Some(Overlay::Picker(picker)) = self.overlay.as_mut() {
            if matches!(picker.kind, PickerKind::Files) && picker.query == query {
                self.file_results = results;
                picker.selected = 0;
            }
        }
    }
}
