mod approvals;
mod changes;
mod input;
mod models;
mod navigation;
mod palette;
mod session;
mod snapshots;
mod state;
mod stream;
mod tasks;
mod view;

pub use super::editor::Composer;
use super::editor::InputHistory;
use super::i18n::tf;
use super::scroll::TranscriptScroll;
use super::shortcuts::InputKeys;
use std::cell::Cell;
use std::time::{Duration, Instant};

use crossterm::event::{KeyCode, KeyEvent, KeyModifiers, MouseEvent};
use serde_json::{json, Value};
use unicode_segmentation::UnicodeSegmentation;

use super::api::{
    ApiError, ChangesView, CommandView, DiffView, FileSearchHit, GoalView, InteractionView,
    MessageView, ModelOption, RestorePlanView, RunInputView, RunView, SkillView, SnapshotView,
    StreamEvent, ThreadSummary, ThreadView, TodoView, ToolsetOption, UsageView, WorkspaceView,
};

const MAX_TIMELINE_ITEMS: usize = 1_000;
pub const RAIL_MIN_WIDTH: u16 = 112;

pub use state::*;

pub struct App {
    pub input_keys: InputKeys,
    pub mouse: super::mouse::MouseState,
    pub theme_name: String,
    pub agent_available: bool,
    pub workspace: WorkspaceView,
    pub workspace_git: super::api::WorkspaceGitView,
    pub threads: Vec<ThreadSummary>,
    pub thread_id: Option<String>,
    pub thread_title: String,
    pub timeline: Vec<TimelineItem>,
    pub composer: Composer,
    pub editor_width: Cell<usize>,
    pub input_history: InputHistory,
    pub recent_models: Vec<String>,
    pub favorite_models: Vec<String>,
    pub edit_requested: bool,
    pub permission_mode: String,
    pending_run_input: Option<(String, String, String)>,
    pending_create: Option<(String, String)>,
    pub run: Option<RunView>,
    pub interactions: Vec<InteractionView>,
    dismissed_interactions: Vec<String>,
    pub file_results: Vec<FileSearchHit>,
    pub models: Vec<ModelOption>,
    pub models_loading: bool,
    pub models_ready: bool,
    pub skills: Vec<SkillView>,
    pub goal: Option<GoalView>,
    pub selected_provider: Option<String>,
    pub selected_model: Option<String>,
    pub selected_effort: String,
    pub toolsets: Vec<ToolsetOption>,
    pub selected_toolsets: Vec<String>,
    pub commands: Vec<CommandView>,
    pub overlay: Option<Overlay>,
    pub navigation: Vec<Overlay>,
    pub help_scroll: TranscriptScroll,
    pub details_open: bool,
    pub rail_auto: bool,
    pub show_thinking: bool,
    pub scroll: TranscriptScroll,
    pub unread: u64,
    stream_run_id: Option<String>,
    stream_epoch: Option<u64>,
    last_applied_stream_seq: u64,
    pub notice: Option<(String, Instant)>,
    pub leader: Option<Instant>,
    pub should_quit: bool,
    pub attached: bool,
    pub can_switch_scope: bool,
    pub switch_scope: bool,
    pub background_active: bool,
}

impl App {
    pub fn new(
        workspace: WorkspaceView,
        threads: Vec<ThreadSummary>,
        thread: Option<ThreadView>,
        run: Option<RunView>,
        attached: bool,
    ) -> Self {
        let mut app = Self {
            theme_name: "auto".into(),
            agent_available: true,
            workspace,
            workspace_git: super::api::WorkspaceGitView::default(),
            threads,
            thread_id: None,
            thread_title: String::new(),
            timeline: Vec::new(),
            composer: Composer::default(),
            editor_width: Cell::new(73),
            input_keys: InputKeys::default(),
            mouse: super::mouse::MouseState::default(),
            input_history: InputHistory::default(),
            recent_models: Vec::new(),
            favorite_models: Vec::new(),
            edit_requested: false,
            permission_mode: "ask".to_string(),
            pending_run_input: None,
            pending_create: None,
            run,
            interactions: Vec::new(),
            dismissed_interactions: Vec::new(),
            file_results: Vec::new(),
            models: Vec::new(),
            models_loading: false,
            models_ready: false,
            skills: Vec::new(),
            goal: None,
            selected_provider: None,
            selected_model: None,
            selected_effort: "auto".into(),
            toolsets: Vec::new(),
            selected_toolsets: Vec::new(),
            commands: Vec::new(),
            overlay: None,
            navigation: Vec::new(),
            help_scroll: TranscriptScroll::default(),
            details_open: false,
            rail_auto: true,
            show_thinking: false,
            scroll: TranscriptScroll::default(),
            unread: 0,
            stream_run_id: None,
            stream_epoch: None,
            last_applied_stream_seq: 0,
            notice: None,
            leader: None,
            should_quit: false,
            attached,
            can_switch_scope: !attached,
            switch_scope: false,
            background_active: false,
        };
        if let Some(thread) = thread {
            app.set_thread(thread);
        }
        app
    }
}

fn command_description(command: &CommandView) -> &str {
    super::i18n::text(match command.name.as_str() {
        "skill" => "Insert a skill reference",
        "plan" => "Explore, then review a plan before execution",
        "goal" => "Work toward a goal with a budget",
        _ => &command.description,
    })
}

fn tool_input(data: &Value) -> Option<(String, String)> {
    let input = data.get("input").or_else(|| data.get("arguments"))?;
    let decoded = input
        .as_str()
        .and_then(|value| serde_json::from_str::<Value>(value).ok());
    let input = decoded.as_ref().unwrap_or(input);
    if let Value::Object(map) = input {
        for (key, label) in [
            ("command", "Command"),
            ("path", "Path"),
            ("pattern", "Pattern"),
            ("url", "URL"),
            ("task", "Task"),
        ] {
            if let Some(value) = map
                .get(key)
                .and_then(Value::as_str)
                .filter(|value| !value.is_empty())
            {
                return Some((label.into(), value.into()));
            }
        }
        if map.is_empty() {
            return None;
        }
    }
    let value = match input {
        Value::Null => return None,
        Value::String(value) => value.clone(),
        value => serde_json::to_string_pretty(value).unwrap_or_default(),
    };
    (!value.is_empty()).then_some(("Input".into(), value))
}

fn truncate(value: &str, max: usize) -> String {
    let mut graphemes = value.graphemes(true);
    let shortened = graphemes.by_ref().take(max).collect::<String>();
    if graphemes.next().is_some() {
        format!("{shortened}...")
    } else {
        shortened
    }
}

fn string_field(value: &Value, key: &str) -> Option<String> {
    value
        .get(key)
        .and_then(Value::as_str)
        .map(ToString::to_string)
}

fn user_title(channel: Option<&str>) -> String {
    match channel.unwrap_or("") {
        "" | "tui" | "webui" | "vscode" | "cli" => "You".to_string(),
        channel => format!("You | {channel}"),
    }
}
