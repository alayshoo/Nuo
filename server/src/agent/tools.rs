//! What a tool is, and the registry the agent loop calls into.
//!
//! Tools are the only way the model acts. Each one declares a JSON schema
//! for the model and parses its arguments into a typed struct, generously
//! (`super::lenient`): whatever has one sensible reading is read that way,
//! and only what can't be read becomes an error the model sees, saying what
//! to send. Unknown keys are refused (`deny_unknown_fields`), unless null:
//! a misspelt key silently dropped would be worse than an error naming the
//! right ones.

use std::{
    collections::{BTreeMap, BTreeSet},
    future::Future,
    pin::Pin,
    sync::Arc,
};

use serde::de::DeserializeOwned;

use crate::{
    gateway::{FunctionSpec, ToolSpec},
    memory::Reach,
    python::File,
    vault::{Domain, Vaults},
};

pub type BoxFuture<'a, T> = Pin<Box<dyn Future<Output = T> + Send + 'a>>;

#[derive(Debug, thiserror::Error, PartialEq)]
pub enum ToolError {
    #[error("invalid arguments: {0}")]
    InvalidArguments(String),
    #[error("{0}")]
    Failed(String),
}

pub trait Tool: Send + Sync {
    fn name(&self) -> &'static str;
    fn description(&self) -> String;
    /// JSON schema of the arguments object.
    fn parameters(&self) -> serde_json::Value;
    fn call<'a>(
        &'a self,
        ctx: &'a mut TurnContext,
        args: serde_json::Value,
    ) -> BoxFuture<'a, Result<serde_json::Value, ToolError>>;
    /// Offered only in the user's main chat (see `chat::main_id`): what Nuo
    /// does on its own, which reports there.
    fn main_only(&self) -> bool {
        false
    }
    /// Offered only where the user reads the replies as they come: not in a
    /// thread, whose replies go to the main chat as a report.
    fn needs_user(&self) -> bool {
        false
    }
}

/// Parse a tool's arguments: `null` is none, a key set to `null` is left
/// out. Use a struct with `deny_unknown_fields`, and `super::lenient`'s `deserialize_with`
/// helpers for numbers and booleans, which the model often quotes.
pub fn parse_args<T: DeserializeOwned>(args: serde_json::Value) -> Result<T, ToolError> {
    serde_json::from_value(super::lenient::arguments(args))
        .map_err(|e| ToolError::InvalidArguments(e.to_string()))
}

/// What kind of conversation a turn is in, which says what Nuo has there.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Kind {
    /// The user's main chat: tools that are [`Tool::main_only`] are offered.
    Main,
    /// A side chat, started on the phone.
    #[default]
    Side,
    /// A task's thread: tools that [`Tool::needs_user`] are not offered.
    Thread,
    /// A side chat started on a computer. Computers reach the calendar,
    /// the notes and the docs only, and read all of these chats: so nothing else may get
    /// into one, whoever writes in it, but the memories and skills the user
    /// lets computers see.
    Computer,
}

/// Nuo's skills in a chat of [`Kind::Computer`], and the tools there besides theirs.
const COMPUTER_SKILLS: &[&str] = &["calendar", "notes"];
/// An allowlist: a new tool isn't there until it is added here. These read
/// nothing of the user's but this conversation's own files, and the
/// memories and skills computers may see (`Kind::reach`).
const COMPUTER_TOOLS: &[&str] = &[
    "ask_user",
    "delete_memory",
    "delete_skill",
    "get_time",
    "load_skill",
    "read_file",
    "read_memory",
    "write_memory",
    "write_skill",
];

impl Kind {
    /// Whether Nuo's own skill `name` can be loaded here.
    pub fn has_skill(self, name: &str) -> bool {
        self != Kind::Computer || COMPUTER_SKILLS.contains(&name)
    }

    /// Whether `tool`, of Nuo's own skill `skill` if any, may be used here.
    pub fn has_tool(self, tool: &str, skill: Option<&str>) -> bool {
        self != Kind::Computer
            || skill.map_or(COMPUTER_TOOLS.contains(&tool), |s| self.has_skill(s))
    }

    /// Which of its memories and the user's skills Nuo has here.
    pub fn reach(self) -> Reach {
        match self {
            Kind::Computer => Reach::Computers,
            _ => Reach::All,
        }
    }
}

/// State that lives for one turn and that tools share.
#[derive(Default)]
pub struct TurnContext {
    pub workspace: Workspace,
    /// The vaults, for tools that read the user's data. None in tests that
    /// don't need them; such tools then say the data isn't available.
    pub vaults: Option<Arc<Vaults>>,
    /// Skills loaded in this conversation, earlier turns included: their
    /// tools are offered to the model.
    pub skills: BTreeSet<String>,
    /// Those loaded during this turn, in order: stored with the turn.
    pub skills_loaded: Vec<String>,
    /// The id of the tool call being run.
    pub call_id: String,
    /// Changes proposed during this turn, stored with it for the user to review.
    pub proposals: Vec<crate::proposals::Proposed>,
    /// The conversation, unless this turn starts it.
    pub conversation_id: Option<i64>,
    /// What kind of conversation it is: says which tools are offered.
    pub kind: Kind,
    /// The user's time zone: times the tools show are in it (see `clock`).
    pub zone: crate::clock::Zone,
    /// Pushes notifications to the phone (see `push`); None outside the server.
    pub push: Option<Arc<crate::push::Pusher>>,
    /// The server's background work (threads, reports): to wake it at
    /// once, or stop a thread's turn.
    pub background: Option<Arc<crate::tasks::Background>>,
    /// The conversation's system prompt, as its first turn rendered it.
    /// None: render one from `memories`.
    pub system_prompt: Option<String>,
    /// Memories as the turn started, for a system prompt rendered now.
    pub memories: Vec<crate::memory::Memory>,
    /// The user's skills as the turn started, for a system prompt rendered now.
    pub user_skills: Vec<crate::user_skills::UserSkill>,
    /// What the model read and wrote of its memories and skills during this turn.
    pub seen: Vec<crate::notes::Seen>,
    /// Versions of memories written during this turn, tied to it when saved.
    pub memory_versions: Vec<i64>,
    /// Versions of the user's skills written during this turn, tied to it when saved.
    pub skill_versions: Vec<i64>,
    /// Model calls tools made themselves (a web search), counted with the
    /// turn's usage and budget.
    pub model_calls: Vec<crate::gateway::Usage>,
    /// What the file reader found in this conversation's files, by digest:
    /// `(how, text)`, from earlier turns and this one.
    pub file_texts: std::collections::HashMap<String, (String, String)>,
    /// Those it found during this turn, stored with it.
    pub read_files: Vec<super::read_file::FileText>,
    /// Charts shown during this turn: the next one's number is one more.
    pub charts: u32,
    /// Questions were asked with `ask_user` during this turn: once is enough.
    pub asked: bool,
    /// Set while the turn runs once a message from the user waits for it:
    /// it then ends after the round it is on. None: nothing can cut it short.
    pub make_way: Option<Arc<MakeWay>>,
}

/// Lets a message from the user end the turn that is running. Asked for a
/// short while at a time: a phone that went away with the message stops
/// asking, and the turn goes on rather than ending for nothing.
#[derive(Debug)]
pub struct MakeWay {
    /// Names the turn, so a request that arrives late doesn't end the next one.
    pub turn: i64,
    until: std::sync::Mutex<Option<std::time::Instant>>,
    /// The user pressed stop: for good, unlike a message that may be taken back.
    stopped: tokio::sync::watch::Sender<bool>,
}

impl MakeWay {
    /// The phone asks again every few seconds while the message waits.
    pub const LASTS: std::time::Duration = std::time::Duration::from_secs(15);

    pub fn new(turn: i64) -> Self {
        Self {
            turn,
            until: Default::default(),
            stopped: tokio::sync::watch::Sender::new(false),
        }
    }

    /// The user wants the turn to end here, message or no message.
    pub fn stop(&self) {
        self.stopped.send_replace(true);
    }

    pub fn is_stopped(&self) -> bool {
        *self.stopped.borrow()
    }

    /// Once the user has pressed stop; at once if they already did.
    pub async fn until_stopped(&self) {
        // The sender lives in `self`, so it can't close first.
        let _ = self.stopped.subscribe().wait_for(|s| *s).await;
    }

    pub fn ask(&self, now: std::time::Instant) {
        *self.until.lock().unwrap() = Some(now + Self::LASTS);
    }

    pub fn take_back(&self) {
        *self.until.lock().unwrap() = None;
    }

    pub fn asked(&self, now: std::time::Instant) -> bool {
        self.until.lock().unwrap().is_some_and(|t| now < t)
    }
}

#[cfg(test)]
mod make_way_tests {
    use super::MakeWay;

    #[test]
    fn it_runs_out_unless_asked_again() {
        let now = std::time::Instant::now();
        let w = MakeWay::new(1);
        assert!(!w.asked(now));
        w.ask(now);
        assert!(w.asked(now + MakeWay::LASTS / 2));
        assert!(!w.asked(now + MakeWay::LASTS));
        w.ask(now + MakeWay::LASTS);
        assert!(w.asked(now + MakeWay::LASTS));
        w.take_back();
        assert!(!w.asked(now + MakeWay::LASTS));
    }
}

impl From<Workspace> for TurnContext {
    fn from(workspace: Workspace) -> Self {
        Self {
            workspace,
            ..Self::default()
        }
    }
}

/// Files produced during a turn (charts, CSVs, data tools' extracts). Python
/// scripts see them at `/work/data`; the API returns them to the phone.
#[derive(Debug, Default)]
pub struct Workspace {
    files: Vec<File>,
    /// Those of `files` still to be read from the chat vault, by name, with
    /// their ids: their bytes are empty until [`Workspace::load`]. Most turns
    /// open no earlier file, and they can be tens of MB.
    unread: BTreeMap<String, i64>,
    /// Names written during this turn (as opposed to carried over).
    changed: BTreeSet<String>,
    /// Earlier files left out because the carried-over budget was spent.
    left_out: Vec<String>,
}

/// Budget for the files a turn writes, and separately for the earlier files
/// it carries over: sizes that are fine to hold in RAM and to send.
pub const WORKSPACE_MAX_BYTES: usize = 64 * 1024 * 1024;

impl Workspace {
    #[cfg(test)]
    pub fn files(&self) -> &[File] {
        assert!(self.unread.is_empty(), "load them first");
        &self.files
    }

    /// The names of its files, read or not.
    pub fn names(&self) -> impl Iterator<Item = &str> {
        self.files.iter().map(|f| f.name.as_str())
    }

    /// Start from files earlier turns stored, newest first, by name and id,
    /// and the names of those left out (see `chat::earlier_file_ids`). They
    /// are read when a tool needs them; until the turn ends its conversation
    /// is busy, so they can't change. They don't count as changed or against
    /// the budget for new files.
    pub fn stored(newest_first: Vec<(String, i64)>, left_out: Vec<String>) -> Self {
        Self {
            files: newest_first
                .iter()
                .map(|(name, _)| File {
                    name: name.clone(),
                    bytes: Vec::new(),
                })
                .collect(),
            unread: newest_first.into_iter().collect(),
            left_out,
            ..Self::default()
        }
    }

    /// Every file, with those not read yet read from the chat vault.
    pub async fn load(&mut self, vaults: Option<&Arc<Vaults>>) -> Result<&[File], ToolError> {
        self.read(vaults, self.unread.clone()).await?;
        Ok(&self.files)
    }

    /// The file called `name`, read if it wasn't yet.
    pub async fn open(
        &mut self,
        vaults: Option<&Arc<Vaults>>,
        name: &str,
    ) -> Result<Option<&File>, ToolError> {
        if let Some((name, &id)) = self.unread.get_key_value(name) {
            let one = BTreeMap::from([(name.clone(), id)]);
            self.read(vaults, one).await?;
        }
        Ok(self.files.iter().find(|f| f.name == name))
    }

    async fn read(
        &mut self,
        vaults: Option<&Arc<Vaults>>,
        wanted: BTreeMap<String, i64>,
    ) -> Result<(), ToolError> {
        if wanted.is_empty() {
            return Ok(());
        }
        let failed = || ToolError::Failed("the conversation's files can't be read now".into());
        let vaults = vaults.cloned().ok_or_else(failed)?;
        let read = tokio::task::spawn_blocking(move || {
            vaults.with_conn(Domain::Chat, |c| {
                wanted
                    .into_iter()
                    .map(|(name, id)| Ok((name, crate::chat::file_bytes(c, id)?)))
                    .collect::<rusqlite::Result<Vec<_>>>()
            })
        })
        .await
        .map_err(|_| failed())?
        .map_err(|e| {
            tracing::error!(error = %e, "reading a conversation's files");
            failed()
        })?;
        for (name, bytes) in read {
            self.unread.remove(&name);
            if let Some(f) = self.files.iter_mut().find(|f| f.name == name) {
                f.bytes = bytes;
            }
        }
        Ok(())
    }

    /// Start from files earlier turns produced, newest first, and the names
    /// of those already left out (see `chat::earlier_files`). They don't
    /// count as changed or against the budget for new files; past their own
    /// budget, older ones are left out too (see [`Workspace::left_out`]).
    #[cfg(test)]
    pub fn seeded(newest_first: Vec<File>, left_out: Vec<String>) -> Self {
        let mut ws = Self {
            left_out,
            ..Self::default()
        };
        let mut carried = 0;
        for f in newest_first {
            if carried + f.bytes.len() <= WORKSPACE_MAX_BYTES {
                carried += f.bytes.len();
                ws.files.push(f);
            } else {
                ws.left_out.push(f.name);
            }
        }
        ws
    }

    /// Add the files sent with this turn's message. They are the person's,
    /// not the turn's: not counted as written, and stored apart
    /// (`chat::save_turn`). Names are already unique in the conversation.
    pub fn add_uploads(&mut self, uploads: &[File]) {
        for f in uploads {
            self.unread.remove(&f.name);
            match self.files.iter().position(|e| e.name == f.name) {
                Some(i) => self.files[i] = f.clone(),
                None => self.files.push(f.clone()),
            }
        }
    }

    /// Earlier files that didn't fit and aren't in `/work/data`.
    pub fn left_out(&self) -> &[String] {
        &self.left_out
    }

    /// The files written during this turn.
    pub fn into_changed(self) -> Vec<File> {
        let changed = self.changed;
        self.files
            .into_iter()
            .filter(|f| changed.contains(&f.name))
            .collect()
    }

    /// Bytes of the files written this turn.
    pub fn written_bytes(&self) -> usize {
        self.files
            .iter()
            .filter(|f| self.changed.contains(&f.name))
            .map(|f| f.bytes.len())
            .sum()
    }

    /// Add or replace a file. False (and nothing changes) if the files
    /// written this turn would go over [`WORKSPACE_MAX_BYTES`].
    pub fn put(&mut self, file: File) -> bool {
        let existing = self.files.iter().position(|f| f.name == file.name);
        let freed = existing
            .filter(|&i| self.changed.contains(&self.files[i].name))
            .map_or(0, |i| self.files[i].bytes.len());
        if self.written_bytes() - freed + file.bytes.len() > WORKSPACE_MAX_BYTES {
            return false;
        }
        self.changed.insert(file.name.clone());
        self.unread.remove(&file.name);
        match existing {
            Some(i) => self.files[i] = file,
            None => self.files.push(file),
        }
        true
    }
}

#[derive(Default, Clone)]
pub struct Registry {
    tools: BTreeMap<&'static str, Arc<dyn Tool>>,
}

impl Registry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, tool: Arc<dyn Tool>) {
        let name = tool.name();
        assert!(
            self.tools.insert(name, tool).is_none(),
            "tool {name} registered twice"
        );
    }

    pub fn get(&self, name: &str) -> Option<&Arc<dyn Tool>> {
        self.tools.get(name)
    }

    pub fn names(&self) -> Vec<&'static str> {
        self.tools.keys().copied().collect()
    }

    pub fn is_empty(&self) -> bool {
        self.tools.is_empty()
    }

    /// Definitions of the tools `offer` accepts, for the model.
    pub fn specs(&self, offer: impl Fn(&str) -> bool) -> Vec<ToolSpec> {
        self.tools
            .values()
            .filter(|t| offer(t.name()))
            .map(|t| {
                ToolSpec::function(FunctionSpec {
                    name: t.name().into(),
                    description: t.description(),
                    parameters: t.parameters(),
                })
            })
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn file(name: &str, len: usize) -> File {
        File {
            name: name.into(),
            bytes: vec![0; len],
        }
    }

    #[test]
    fn workspace_replaces_by_name_and_caps_size() {
        let mut ws = Workspace::default();
        assert!(ws.put(file("a", 10)));
        assert!(ws.put(file("a", 20)));
        assert_eq!(ws.files().len(), 1);
        assert_eq!(ws.written_bytes(), 20);
        assert!(!ws.put(file("b", WORKSPACE_MAX_BYTES)));
        assert_eq!(ws.written_bytes(), 20);
        assert!(
            ws.put(file("a", WORKSPACE_MAX_BYTES)),
            "replacing frees the old size"
        );
    }

    #[test]
    fn old_files_neither_crowd_out_new_ones_nor_hide_silently() {
        let half = WORKSPACE_MAX_BYTES / 2 + 1;
        let mut ws = Workspace::seeded(
            vec![file("newest", half), file("older", half), file("small", 1)],
            vec!["ancient".into()],
        );
        assert_eq!(ws.left_out(), ["ancient", "older"]);
        let names: Vec<_> = ws.files().iter().map(|f| f.name.as_str()).collect();
        assert_eq!(names, ["newest", "small"]);
        // The full budget is still there for this turn's files.
        assert!(ws.put(file("new", WORKSPACE_MAX_BYTES)));
    }

    #[tokio::test]
    async fn stored_files_are_read_when_needed_and_stay_in_order() {
        let dir = tempfile::tempdir().unwrap();
        let vaults = Arc::new(Vaults::new(dir.path()));
        vaults.unlock(Domain::Chat, &[7; 32], true).unwrap();
        vaults
            .with_conn(Domain::Chat, |c| {
                c.execute_batch(
                    "INSERT INTO conversations (id, title, created_at, updated_at) VALUES (1, 'x', 0, 0);
                     INSERT INTO turns (id, conversation_id, model, stop, started_at, finished_at,
                        model_calls, prompt_tokens, completion_tokens, cost_usd, trace)
                     VALUES (1, 1, 'm', 'done', 0, 0, 1, 0, 0, 0, '[]');
                     INSERT INTO files (conversation_id, turn_id, name, media_type, bytes, created_at)
                     VALUES (1, 1, 'a', 't', x'00', 0), (1, 1, 'b', 't', x'62', 0),
                            (1, 1, 'c', 't', x'63', 0), (1, 1, 'a', 't', x'61', 0),
                            (1, 1, 'big', 't', zeroblob(9), 0);",
                )
            })
            .unwrap();
        let stored = || {
            let (files, left_out) = vaults
                .with_conn(Domain::Chat, |c| crate::chat::earlier_file_ids(c, 1, 5))
                .unwrap();
            Workspace::stored(files, left_out)
        };
        let seen = |files: &[File]| -> Vec<(String, Vec<u8>)> {
            files
                .iter()
                .map(|f| (f.name.clone(), f.bytes.clone()))
                .collect()
        };
        let v = Some(&vaults);

        // The same files, in the same order, as reading them all at once.
        let all = vaults
            .with_conn(Domain::Chat, |c| crate::chat::earlier_files(c, 1, 5))
            .unwrap();
        let mut ws = stored();
        assert_eq!(ws.left_out(), ["big"]);
        assert_eq!(ws.names().collect::<Vec<_>>(), ["a", "c", "b"]);
        assert_eq!(seen(ws.load(v).await.unwrap()), seen(&all.0));
        assert!(ws.into_changed().is_empty());

        // One at a time; what this turn wrote or was sent isn't read over.
        let mut ws = stored();
        assert_eq!(ws.open(v, "b").await.unwrap().unwrap().bytes, b"b");
        assert_eq!(ws.unread.len(), 2);
        assert!(ws.open(v, "nope").await.unwrap().is_none());
        assert!(ws.put(file("a", 3)));
        ws.add_uploads(&[file("c", 2)]);
        assert_eq!(ws.open(v, "a").await.unwrap().unwrap().bytes, [0; 3]);
        assert_eq!(
            seen(ws.load(v).await.unwrap()),
            [
                ("a".into(), vec![0; 3]),
                ("c".into(), vec![0; 2]),
                ("b".into(), b"b".to_vec())
            ]
        );
        assert_eq!(seen(&ws.into_changed()), [("a".into(), vec![0; 3])]);

        // Never an empty file in place of one that can't be read.
        let mut ws = stored();
        vaults.lock(Domain::Chat);
        assert!(ws.load(v).await.is_err());
        assert!(ws.open(v, "b").await.is_err());
        assert!(ws.load(None).await.is_err());
    }

    #[test]
    fn only_files_written_this_turn_count_as_changed() {
        let mut ws = Workspace::seeded(vec![file("old", 1), file("kept", 1)], vec![]);
        assert_eq!(ws.files().len(), 2);
        ws.put(file("old", 2));
        ws.put(file("new", 3));
        let changed: Vec<_> = ws.into_changed().into_iter().map(|f| f.name).collect();
        assert_eq!(changed, ["old", "new"]);
    }

    #[test]
    fn parse_args_reads_generously() {
        #[derive(serde::Deserialize, Debug, PartialEq)]
        #[serde(deny_unknown_fields)]
        struct A {
            #[serde(deserialize_with = "crate::agent::lenient::int")]
            x: i64,
            #[serde(default, deserialize_with = "crate::agent::lenient::opt_bool")]
            y: Option<bool>,
        }
        let a = |v| parse_args::<A>(v);
        let want = A { x: 1, y: None };
        assert_eq!(a(serde_json::json!({"x": 1})).unwrap(), want);
        assert_eq!(a(serde_json::json!({"x": "1", "y": null})).unwrap(), want);
        assert_eq!(a(serde_json::json!({"x": 1, "stray": null})).unwrap(), want);
        let e = a(serde_json::json!({"x": 1, "stray": 2})).unwrap_err();
        assert!(e.to_string().contains("unknown field `stray`"), "{e}");
        assert_eq!(a(serde_json::json!("{\"x\": 1}")).unwrap(), want);
        assert_eq!(
            a(serde_json::json!({"x": 1, "y": "true"})).unwrap(),
            A {
                x: 1,
                y: Some(true)
            }
        );
        // What can't be read is still an error, saying what's missing.
        let e = a(serde_json::json!(null)).unwrap_err();
        assert!(e.to_string().contains("missing field `x`"), "{e}");
    }
}
