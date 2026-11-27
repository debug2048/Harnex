use super::*;

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum TimelineKind {
    User,
    Assistant,
    Thinking,
    Tool,
    Notice,
    Warning,
    Error,
}

#[derive(Clone, Debug)]
pub struct TimelineItem {
    pub kind: TimelineKind,
    pub title: String,
    pub content: String,
    pub purpose: Option<String>,
    pub tool_input: Option<(String, String)>,
    pub queued: bool,
    pub sequence: u64,
    pub content_complete: bool,
    pub call_id: Option<String>,
    pub running: bool,
    pub failed: bool,
}

impl TimelineItem {
    pub(super) fn message(
        kind: TimelineKind,
        title: impl Into<String>,
        content: impl Into<String>,
    ) -> Self {
        Self {
            kind,
            title: title.into(),
            content: content.into(),
            purpose: None,
            tool_input: None,
            queued: false,
            sequence: 0,
            content_complete: false,
            call_id: None,
            running: false,
            failed: false,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CommandGroup {
    Conversation,
    Task,
    Display,
}

impl CommandGroup {
    pub fn title(&self) -> &'static str {
        match self {
            Self::Conversation => "Current conversation",
            Self::Task => "Current task",
            Self::Display => "Settings",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum PanelKind {
    Thread,
    Changes,
    Inputs,
    Snapshots,
    Restore,
    Goal,
    Todos,
}

#[derive(Clone, Copy, Debug)]
pub enum PickerKind {
    Language,
    Themes,
    Commands,
    CommandGroup(CommandGroup),
    Permissions,
    Threads,
    Files,
    Models,
    Efforts,
    InputKeys,
    Skills,
    Toolsets,
    Slash,
    InputHistory,
}

#[derive(Clone, Debug)]
pub struct PickerState {
    pub kind: PickerKind,
    pub query: String,
    pub selected: usize,
}

#[derive(Clone, Debug)]
pub struct InteractionState {
    pub scroll: u16,
    pub interaction: InteractionView,
    pub input: Composer,
    pub rejecting: bool,
}

#[derive(Clone, Debug)]
pub struct ChangesState {
    pub view: ChangesView,
    pub selected: usize,
    pub diff: Option<DiffView>,
    pub scroll: u16,
}

#[derive(Clone, Debug)]
pub struct RunInputsState {
    pub inputs: Vec<RunInputView>,
    pub selected: usize,
}

#[derive(Clone, Debug)]
pub struct SnapshotsState {
    pub snapshots: Vec<SnapshotView>,
    pub selected: usize,
}

#[derive(Clone, Debug)]
pub struct RestoreState {
    pub snapshot: SnapshotView,
    pub plan: RestorePlanView,
}

#[derive(Clone, Debug)]
pub struct GoalState {
    pub goal: GoalView,
    pub feedback: Composer,
    pub reviewing: bool,
}

#[derive(Clone, Debug)]
pub struct TextView {
    pub title: String,
    pub text: String,
    pub scroll: TranscriptScroll,
    pub draft: bool,
}

#[derive(Clone, Debug)]
pub enum Overlay {
    Loading(PanelKind),
    Help,
    Picker(PickerState),
    Interaction(InteractionState),
    Changes(ChangesState),
    RunInputs(RunInputsState),
    Snapshots(SnapshotsState),
    Restore(RestoreState),
    Goal(GoalState),
    Todos(Vec<TodoView>),
    Context,
    ConfirmYolo,
    ConfirmExit,
    Text(TextView),
}

#[derive(Clone, Debug)]
pub enum Effect {
    PasteClipboard,
    Copy {
        text: String,
        label: &'static str,
    },
    ExportConversation {
        thread_id: String,
        title: String,
    },
    EditDraft,
    SetTheme(String),
    SetLanguage(super::super::i18n::Language),
    SetInputKeys(InputKeys),
    Preview(String),
    CreateRun {
        request_id: String,
        thread_id: Option<String>,
        input: String,
        permission_mode: String,
        provider: Option<String>,
        model: Option<String>,
        reasoning_effort: String,
        toolsets: Vec<String>,
    },
    EnqueueInput {
        request_id: String,
        run_id: String,
        input: String,
        mode: String,
    },
    CancelRun(String),
    LoadThread(String),
    LoadThreads,
    ResolveInteraction {
        interaction: InteractionView,
        body: Value,
    },
    LoadChanges(String),
    LoadDiff {
        run_id: String,
        path: String,
    },
    SearchFiles(String),
    LoadModels,
    LoadRunInputs(String),
    WithdrawInput {
        run_id: String,
        input_id: String,
    },
    LoadSnapshots(String),
    LoadRestorePlan {
        thread_id: String,
        snapshot: SnapshotView,
        mode: String,
    },
    RestoreSnapshot {
        thread_id: String,
        seq: u64,
        mode: String,
        history_revision: Option<u64>,
        command_id: String,
    },
    BranchSnapshot {
        thread_id: String,
        seq: u64,
    },
    LoadGoal(String),
    GoalControl {
        run: RunView,
        action: String,
    },
    GoalReview {
        run: RunView,
        decision: String,
        feedback: Option<String>,
    },
    LoadTodos(String),
    LoadSkills,
    LoadToolsets,
    LoadCommands,
    SetPermissionMode {
        thread_id: String,
        mode: String,
    },
    Redraw,
    Quit,
}

#[derive(Clone, Debug, Default)]
pub struct StreamDirective {
    pub refresh_interactions: bool,
    pub terminal: bool,
    pub refresh_inputs: bool,
    pub refresh_goal: bool,
}
