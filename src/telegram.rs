use anyhow::{anyhow, bail, ensure, Context, Result};
use grammers_client::{
    client::{DialogIter, LoginToken, PasswordToken},
    media::Media,
    message::{InputMessage, Message},
    peer::Peer,
    Client, SenderPool, SignInError,
};
use grammers_session::{
    storages::SqliteSession,
    types::{PeerId, PeerRef},
    Session,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::Arc,
};
use tokio::task::JoinHandle;

const PAGE: usize = 40;
use std::sync::atomic::{AtomicU64, Ordering};
pub(crate) static CHANGE: AtomicU64 = AtomicU64::new(0);

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub(crate) enum Command {
    Connect {
        api_id: i32,
    },
    Phone {
        number: String,
        api_hash: String,
    },
    Code {
        code: String,
    },
    Password {
        password: String,
    },
    Dialogs {
        restart: bool,
    },
    Resolve {
        username: String,
    },
    History {
        chat: i64,
        before: i32,
        query: String,
    },
    Read {
        chat: i64,
    },
    Send {
        chat: i64,
        text: String,
        reply: Option<i32>,
    },
    Edit {
        chat: i64,
        id: i32,
        text: String,
    },
    Delete {
        chat: i64,
        id: i32,
    },
    Forward {
        chat: i64,
        id: i32,
        to: i64,
    },
    Upload {
        chat: i64,
        path: PathBuf,
        name: String,
        caption: String,
        reply: Option<i32>,
    },
    Download {
        chat: i64,
        id: i32,
        path: PathBuf,
    },
    Saved,
    ResetLogin,
    Logout,
}

enum Login {
    Phone,
    Code(LoginToken),
    Password(Option<PasswordToken>),
    Ready,
}

pub(crate) struct Account {
    api_id: i32,
    client: Client,
    session: Arc<SqliteSession>,
    runner: JoinHandle<()>,
    updates: JoinHandle<()>,
    start_updates: Option<tokio::sync::oneshot::Sender<()>>,
    login: Login,
    dialogs: Option<DialogIter>,
    peers: HashMap<i64, PeerRef>,
}

impl Drop for Account {
    fn drop(&mut self) {
        self.updates.abort();
        self.runner.abort();
    }
}

impl Account {
    async fn connect(directory: &Path, api_id: i32) -> Result<Self> {
        ensure!(api_id > 0, "API ID должен быть положительным числом");
        let session = Arc::new(SqliteSession::open(directory.join("telegram.sqlite")).await?);
        let SenderPool {
            runner,
            handle,
            updates,
        } = SenderPool::new(session.clone(), api_id);
        let client = Client::new(handle);
        let runner = tokio::spawn(async move {
            runner.run().await;
        });
        let (start_updates, ready) = tokio::sync::oneshot::channel();
        let observer = client.clone();
        let updates = tokio::spawn(async move {
            if ready.await.is_err() {
                return;
            }
            let Ok(mut events) = observer.stream_updates(updates, Default::default()).await else {
                return;
            };
            loop {
                use grammers_client::update::Update;
                match events.next().await {
                    Ok(
                        Update::NewMessage(_)
                        | Update::MessageEdited(_)
                        | Update::MessageDeleted(_),
                    ) => {
                        CHANGE.fetch_add(1, Ordering::Relaxed);
                    }
                    Ok(_) => {}
                    Err(_) => tokio::time::sleep(std::time::Duration::from_secs(5)).await,
                }
            }
        });
        let mut account = Self {
            api_id,
            client,
            session,
            runner,
            updates,
            start_updates: Some(start_updates),
            login: Login::Phone,
            dialogs: None,
            peers: HashMap::new(),
        };
        if account.client.is_authorized().await? {
            account.login = Login::Ready;
        }
        Ok(account)
    }

    fn state(&mut self) -> Value {
        if matches!(self.login, Login::Ready) {
            if let Some(start) = self.start_updates.take() {
                let _ = start.send(());
            }
        }
        let stage = match self.login {
            Login::Phone => "phone",
            Login::Code(_) => "code",
            Login::Password(_) => "password",
            Login::Ready => "ready",
        };
        json!({"stage":stage})
    }

    async fn peer(&self, id: i64) -> Result<PeerRef> {
        if let Some(peer) = self.peers.get(&id) {
            return Ok(*peer);
        }
        let id = PeerId::from_bot_api_dialog_id(id).context("Неизвестный чат")?;
        self.session
            .peer_ref(id)
            .await?
            .context("Обновите список чатов")
    }

    async fn command(&mut self, command: Command) -> Result<Value> {
        match command {
            Command::Phone { number, api_hash } => {
                ensure!(!matches!(self.login, Login::Ready), "Вход уже выполнен");
                ensure!(
                    api_hash.len() == 32 && api_hash.bytes().all(|c| c.is_ascii_hexdigit()),
                    "Проверьте API Hash"
                );
                let phone = normalize_phone(&number)?;
                let token = self.client.request_login_code(&phone, &api_hash).await?;
                self.login = Login::Code(token);
                Ok(self.state())
            }
            Command::Code { code } => {
                let Login::Code(token) = &self.login else {
                    bail!("Запросите код входа");
                };
                match self.client.sign_in(token, code.trim()).await {
                    Ok(_) => self.login = Login::Ready,
                    Err(SignInError::PasswordRequired(token)) => {
                        self.login = Login::Password(Some(token))
                    }
                    Err(SignInError::InvalidCode) => bail!("Неверный код входа"),
                    Err(error) => return Err(error.into()),
                }
                Ok(self.state())
            }
            Command::Password { password } => {
                let Login::Password(slot) = &mut self.login else {
                    bail!("Сначала введите код входа");
                };
                let token = match slot.take() {
                    Some(t) => t,
                    None => PasswordToken::new(
                        self.client
                            .invoke(&grammers_client::tl::functions::account::GetPassword {})
                            .await?
                            .into(),
                    ),
                };
                match self.client.check_password(token, password).await {
                    Ok(_) => self.login = Login::Ready,
                    Err(SignInError::InvalidPassword(token)) => {
                        *slot = Some(token);
                        bail!("Неверный облачный пароль");
                    }
                    Err(error) => return Err(error.into()),
                }
                Ok(self.state())
            }
            action => {
                ensure!(
                    matches!(self.login, Login::Ready),
                    "Сначала войдите в Telegram"
                );
                self.chat_command(action).await
            }
        }
    }

    async fn chat_command(&mut self, command: Command) -> Result<Value> {
        match command {
            Command::Dialogs { restart } => {
                if restart || self.dialogs.is_none() {
                    self.dialogs = Some(self.client.iter_dialogs());
                }
                let iter = self.dialogs.as_mut().context("Обновите список чатов")?;
                let mut items = Vec::new();
                while items.len() < PAGE {
                    let Some(dialog) = iter.next().await? else {
                        break;
                    };
                    let reference = dialog.peer_ref();
                    let Some(id) = reference.id.bot_api_dialog_id() else {
                        continue;
                    };
                    self.peers.insert(id, reference);
                    items.push(json!({"id":id, "name":peer_name(dialog.peer()),
                        "preview":dialog.last_message.as_ref().filter(|m| !restricted(m)).map(display_text).unwrap_or_default()}));
                }
                Ok(json!({"more":items.len()==PAGE,"items":items}))
            }
            Command::Saved => {
                let me = self.client.get_me().await?;
                let reference = me
                    .to_ref()
                    .await
                    .map_err(|e| anyhow!(e.to_string()))?
                    .context("Чат недоступен")?;
                let id = reference.id.bot_api_dialog_id().context("Чат недоступен")?;
                self.peers.insert(id, reference);
                Ok(json!({"id":id,"name":"Избранное"}))
            }
            Command::Resolve { username } => {
                let name = username.trim().trim_start_matches('@');
                ensure!(!name.is_empty(), "Введите имя пользователя");
                let p = self
                    .client
                    .resolve_username(name)
                    .await?
                    .context("Пользователь не найден")?;
                let reference = p
                    .to_ref()
                    .await
                    .map_err(|e| anyhow!(e.to_string()))?
                    .context("Чат недоступен")?;
                let id = reference.id.bot_api_dialog_id().context("Чат недоступен")?;
                self.peers.insert(id, reference);
                Ok(json!({"id":id, "name":peer_name(&p)}))
            }
            Command::History {
                chat,
                before,
                query,
            } => {
                let peer = self.peer(chat).await?;
                let mut items = Vec::new();
                if query.trim().is_empty() {
                    let mut iter = self
                        .client
                        .iter_messages(peer)
                        .offset_id(before)
                        .limit(PAGE);
                    while let Some(m) = iter.next().await? {
                        items.push(message_row(&m));
                    }
                } else {
                    let mut iter = self
                        .client
                        .search_messages(peer)
                        .query(query.trim())
                        .offset_id(before)
                        .limit(PAGE);
                    while let Some(m) = iter.next().await? {
                        items.push(message_row(&m));
                    }
                }
                Ok(json!({"more":items.len()==PAGE,"items":items}))
            }
            Command::Read { chat } => {
                self.client.mark_as_read(self.peer(chat).await?).await?;
                Ok(json!({}))
            }
            Command::Send { chat, text, reply } => {
                validate_text(&text)?;
                let msg = InputMessage::new().text(text).reply_to(reply);
                let m = self
                    .client
                    .send_message(self.peer(chat).await?, msg)
                    .await?;
                Ok(message_row(&m))
            }
            Command::Edit { chat, id, text } => {
                validate_text(&text)?;
                self.client
                    .edit_message(self.peer(chat).await?, id, text)
                    .await?;
                Ok(json!({}))
            }
            Command::Delete { chat, id } => {
                self.client
                    .delete_messages(self.peer(chat).await?, &[id])
                    .await?;
                Ok(json!({}))
            }
            Command::Forward { chat, id, to } => {
                self.client
                    .forward_messages(self.peer(to).await?, &[id], self.peer(chat).await?)
                    .await?;
                Ok(json!({}))
            }
            Command::Upload {
                chat,
                path,
                name,
                caption,
                reply,
            } => {
                let peer = self.peer(chat).await?;
                let mut file = tokio::fs::File::open(path).await?;
                let size = usize::try_from(file.metadata().await?.len())?;
                ensure!(size > 0, "Файл пуст");
                let uploaded = self.client.upload_stream(&mut file, size, name).await?;
                let msg = InputMessage::new()
                    .text(caption)
                    .reply_to(reply)
                    .document(uploaded);
                Ok(message_row(&self.client.send_message(peer, msg).await?))
            }
            Command::Download { chat, id, path } => {
                let messages = self
                    .client
                    .get_messages_by_id(self.peer(chat).await?, &[id])
                    .await?;
                let msg = messages
                    .first()
                    .and_then(Option::as_ref)
                    .context("Сообщение удалено")?;
                ensure!(!restricted(msg), "Сохранение этого вложения недоступно");
                ensure!(
                    msg.download_media(path).await?,
                    "Это вложение нельзя скачать"
                );
                Ok(json!({}))
            }
            Command::Logout => {
                self.client.sign_out().await?;
                Ok(json!({"stage":"phone"}))
            }
            _ => bail!("Недопустимая команда"),
        }
    }
}

fn normalize_phone(raw: &str) -> Result<String> {
    let value: String = raw
        .trim()
        .chars()
        .filter(|c| !matches!(c, ' ' | '(' | ')' | '-'))
        .collect();
    let digits = value.strip_prefix('+').unwrap_or("");
    ensure!(
        (5..=15).contains(&digits.len()) && digits.bytes().all(|c| c.is_ascii_digit()),
        "Введите номер в международном формате, начиная с +"
    );
    Ok(value)
}

fn validate_text(text: &str) -> Result<()> {
    ensure!(!text.trim().is_empty(), "Введите сообщение");
    ensure!(
        text.chars().count() <= 4096,
        "Сообщение длиннее 4096 символов"
    );
    Ok(())
}

fn peer_name(peer: &Peer) -> String {
    if let Peer::User(user) = peer {
        if user.is_self() {
            return "Избранное".into();
        }
        let name = user.full_name();
        if !name.is_empty() {
            return name;
        }
    }
    peer.name().unwrap_or("Чат").to_owned()
}

fn attachment(msg: &Message) -> Option<String> {
    match msg.media()? {
        Media::Photo(_) => Some(format!("photo-{}.jpg", msg.id())),
        Media::Document(doc) => Some(doc.name().unwrap_or("document").to_owned()),
        Media::Sticker(_) => Some(format!("sticker-{}", msg.id())),
        _ => None,
    }
}

fn display_text(msg: &Message) -> String {
    if !msg.text().is_empty() {
        return msg.text().to_owned();
    }
    attachment(msg).unwrap_or_else(|| {
        if msg.media().is_some() {
            "Медиа".into()
        } else {
            "Событие чата".into()
        }
    })
}

fn restricted(msg: &Message) -> bool {
    use grammers_client::tl::enums::{Message as Raw, MessageMedia};
    match &msg.raw {
        Raw::Message(m) => {
            m.noforwards
                || m.ttl_period.is_some()
                || match &m.media {
                    Some(MessageMedia::Photo(p)) => p.ttl_seconds.is_some(),
                    Some(MessageMedia::Document(d)) => d.ttl_seconds.is_some(),
                    _ => false,
                }
        }
        Raw::Service(m) => m.ttl_period.is_some(),
        _ => false,
    }
}

fn message_row(msg: &Message) -> Value {
    json!({"id":msg.id(), "text":display_text(msg), "body":msg.text(), "out":msg.outgoing(),
        "sender":msg.sender().map(peer_name).unwrap_or_default(), "time":msg.date().as_second(),
        "reply":msg.reply_to_message_id(), "restricted":restricted(msg), "file":attachment(msg)})
}

pub(crate) async fn dispatch(
    account: &mut Option<Account>,
    dir: &Path,
    cmd: Command,
) -> Result<Value> {
    if let Command::Connect { api_id } = cmd {
        if let Some(current) = account.as_mut() {
            ensure!(
                current.api_id == api_id,
                "Завершите текущий сеанс перед сменой API ID"
            );
            return Ok(current.state());
        }
        let mut opened = Account::connect(dir, api_id).await?;
        let state = opened.state();
        *account = Some(opened);
        return Ok(state);
    }
    if matches!(cmd, Command::ResetLogin) {
        ensure!(
            !account
                .as_ref()
                .is_some_and(|a| matches!(a.login, Login::Ready)),
            "Сначала выйдите из аккаунта"
        );
        *account = None;
        return Ok(json!({}));
    }
    let snapshot = match &cmd {
        Command::Dialogs { restart: true } => Some(crate::cache::file(dir, None)),
        Command::History {
            chat,
            before: 0,
            query,
        } if query.is_empty() => Some(crate::cache::file(dir, Some(*chat))),
        _ => None,
    };
    let invalidate = match &cmd {
        Command::Delete { chat, .. } | Command::Edit { chat, .. } => Some(*chat),
        _ => None,
    };
    let logout = matches!(cmd, Command::Logout);
    let response = account
        .as_mut()
        .context("Подключитесь к Telegram")?
        .command(cmd)
        .await?;
    if let Some(path) = snapshot {
        let _ = crate::cache::store(&path, &response);
    }
    if let Some(id) = invalidate {
        for key in [Some(id), None] {
            let _ = std::fs::remove_file(crate::cache::file(dir, key));
        }
    }
    if logout {
        // The authorized key is revoked by sign_out. Use a new database for the next account.
        *account = None;
    }
    Ok(response)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn checks_phone_and_text_without_altering_message_contents() {
        assert_eq!(
            normalize_phone("+7 (900) 123-45-67").unwrap(),
            "+79001234567"
        );
        for bad in ["123456789", "+12345abc", "+1234567890123456"] {
            assert!(normalize_phone(bad).is_err());
        }
        assert!(validate_text("  привет 🦀\n").is_ok());
        assert!(validate_text(" \n").is_err());
        assert!(validate_text(&"🦀".repeat(4097)).is_err());
    }
    #[test]
    fn unsigned_session_rejects_chat_actions_offline() {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let cmd =
            serde_json::from_str(r#"{"op":"history","chat":12,"before":0,"query":""}"#).unwrap();
        assert!(rt
            .block_on(dispatch(&mut None, Path::new("."), cmd))
            .is_err());
    }
}
