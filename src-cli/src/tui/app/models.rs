use super::*;

impl App {
    pub(super) fn choose_model(&mut self, provider: String, model: String, remember: bool) {
        let id = format!("{provider}:{model}");
        self.selected_provider = Some(provider.clone());
        self.selected_model = Some(model.clone());
        let reset_effort = self.reconcile_effort();
        if remember {
            self.recent_models.retain(|entry| entry != &id);
            self.recent_models.insert(0, id);
            self.recent_models.truncate(12);
        }
        self.push_notice(tf!(
            "Next task: {provider}:{model} | effort: {}{}",
            "下次任务：{provider}:{model} | 推理强度：{}{}",
            self.selected_effort,
            if reset_effort {
                super::super::i18n::text(" (unsupported level reset to auto)")
            } else {
                ""
            }
        ));
    }

    pub(super) fn model_selection(&self) -> super::super::local::ModelSelection {
        super::super::local::ModelSelection {
            provider: self.selected_provider.clone(),
            model: self.selected_model.clone(),
            effort: self.selected_effort.clone(),
        }
    }

    pub(super) fn restore_model_selection(
        &mut self,
        selection: super::super::local::ModelSelection,
    ) {
        self.selected_provider = selection.provider;
        self.selected_model = selection.model;
        self.selected_effort = if selection.effort.is_empty() {
            "auto".into()
        } else {
            selection.effort
        };
    }

    pub fn selected_catalog_model(&self) -> Option<&ModelOption> {
        if self.selected_provider.is_some() || self.selected_model.is_some() {
            self.models.iter().find(|item| {
                self.selected_provider
                    .as_deref()
                    .is_some_and(|provider| item.provider.eq_ignore_ascii_case(provider))
                    && self.selected_model.as_deref() == Some(item.model.as_str())
            })
        } else {
            self.models
                .iter()
                .find(|item| item.default)
                .or_else(|| self.models.first())
        }
    }

    pub fn effort_choices(&self) -> Vec<String> {
        let Some(model) = self.selected_catalog_model() else {
            return Vec::new();
        };
        if self.agent_available {
            if let Some(required) = &model.function_tool_reasoning_effort {
                return model
                    .reasoning_efforts
                    .iter()
                    .filter(|value| *value == required)
                    .cloned()
                    .collect();
            }
        }
        model.reasoning_efforts.clone()
    }

    pub(super) fn reconcile_effort(&mut self) -> bool {
        if self.models_ready
            && self.selected_effort != "auto"
            && !self.effort_choices().contains(&self.selected_effort)
        {
            self.selected_effort = "auto".into();
            return true;
        }
        if self.models_ready && self.selected_effort != "auto" {
            if let Some(model) = self.selected_catalog_model().cloned() {
                self.selected_provider = Some(model.provider);
                self.selected_model = Some(model.model);
            }
        }
        false
    }

    pub fn set_models(&mut self, models: Vec<ModelOption>) {
        self.models = models;
        self.models_loading = false;
        self.models_ready = true;
        if self.reconcile_effort() {
            self.push_notice("Model capabilities changed; effort reset to auto");
        }
    }

    pub(super) fn open_efforts(&mut self) -> Vec<Effect> {
        if let Some(overlay) = self.overlay.take() {
            self.navigation.push(overlay);
        }
        self.overlay = Some(Overlay::Picker(PickerState {
            kind: PickerKind::Efforts,
            query: String::new(),
            selected: 0,
        }));
        self.models_loading = true;
        vec![Effect::LoadModels]
    }

    pub(super) fn cycle_recent_model(&mut self) -> Vec<Effect> {
        if self.recent_models.is_empty() {
            return self.open_models();
        }
        let current = format!(
            "{}:{}",
            self.selected_provider.as_deref().unwrap_or(""),
            self.selected_model.as_deref().unwrap_or("")
        );
        let next = self
            .recent_models
            .iter()
            .position(|entry| entry == &current)
            .map(|at| (at + 1) % self.recent_models.len())
            .unwrap_or(0);
        let id = self.recent_models[next].clone();
        if let Some((provider, model)) = id.split_once(':') {
            self.choose_model(provider.into(), model.into(), false);
        }
        Vec::new()
    }

    pub(super) fn open_models(&mut self) -> Vec<Effect> {
        self.models_loading = true;
        if let Some(overlay) = self.overlay.take() {
            if !matches!(
                overlay,
                Overlay::Picker(PickerState {
                    kind: PickerKind::Models,
                    ..
                })
            ) {
                self.navigation.push(overlay);
            }
        }
        self.overlay = Some(Overlay::Picker(PickerState {
            kind: PickerKind::Models,
            query: String::new(),
            selected: 0,
        }));
        vec![Effect::LoadModels]
    }
}
