pub mod bridge;
pub mod config;
pub mod detector;
pub mod downloader;
pub mod history;
pub mod models;
pub mod muxer;
pub mod postprocess;
pub mod streaming;

use anyhow::{anyhow, Result};
use chrono::Utc;
use history::HistoryStore;
use models::{
    ContentType, DownloadStage, DownloadTask, OpenDmConfig, PendingIntercept, ProbeResult,
    StartDownloadRequest, ToolStatus,
};
use reqwest::Client;
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::{watch, RwLock, Semaphore};
use uuid::Uuid;

#[derive(Clone)]
pub struct OpenDmEngine {
    pub client: Client,
    pub config: Arc<RwLock<OpenDmConfig>>,
    pub config_path: PathBuf,
    pub tool_status: Arc<RwLock<ToolStatus>>,
    pub tasks: Arc<RwLock<HashMap<Uuid, DownloadTask>>>,
    pub cancel_tokens: Arc<RwLock<HashMap<Uuid, watch::Sender<bool>>>>,
    pub pending_intercepts: Arc<RwLock<VecDeque<PendingIntercept>>>,
    pub history: HistoryStore,
    pub queue_semaphore: Arc<RwLock<Arc<Semaphore>>>,
}

impl OpenDmEngine {
    /// Stage 1: Initialisation OpenDM (config, tools, SQLite history, queue, scheduler)
    pub async fn new() -> Result<Self> {
        Self::new_with_dirs(None, None).await
    }

    pub async fn new_with_dirs(
        data_dir: Option<PathBuf>,
        download_dir_override: Option<PathBuf>,
    ) -> Result<Self> {
        let config_path = data_dir
            .as_ref()
            .map(|d| d.join("config.json"))
            .unwrap_or_else(config::config_file_path);
        let mut cfg = config::load_or_create_config_at(&config_path).await;
        if let Some(ref dl) = download_dir_override {
            cfg.download_dir = dl.to_string_lossy().to_string();
        }
        if let Some(ref d) = data_dir {
            cfg.temp_dir = d.join("temp").to_string_lossy().to_string();
        }
        let tools = config::initialize_environment(&cfg).await?;
        let history = match data_dir {
            Some(ref d) => {
                std::fs::create_dir_all(d)?;
                HistoryStore::open(&d.join("history.db"))?
            }
            None => HistoryStore::open_default()?,
        };
        let loaded_tasks = history.load_all().unwrap_or_default();

        let mut tasks_map = HashMap::new();
        for t in loaded_tasks {
            tasks_map.insert(t.id, t);
        }

        let client = Client::builder()
            .user_agent("OpenDM/0.1 (Multi-Segment Download Manager)")
            .build()?;

        let semaphore = Arc::new(Semaphore::new(cfg.max_concurrent_downloads.max(1)));

        let engine = Self {
            client,
            config: Arc::new(RwLock::new(cfg)),
            config_path,
            tool_status: Arc::new(RwLock::new(tools)),
            tasks: Arc::new(RwLock::new(tasks_map)),
            cancel_tokens: Arc::new(RwLock::new(HashMap::new())),
            pending_intercepts: Arc::new(RwLock::new(VecDeque::new())),
            history,
            queue_semaphore: Arc::new(RwLock::new(semaphore)),
        };

        engine.spawn_scheduler();
        Ok(engine)
    }

    fn spawn_scheduler(&self) {
        let engine = self.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(tokio::time::Duration::from_secs(1)).await;
                let now = Utc::now();
                let due_ids: Vec<Uuid> = {
                    let tasks = engine.tasks.read().await;
                    tasks
                        .values()
                        .filter(|t| {
                            t.stage == DownloadStage::Scheduled
                                && t.scheduled_at.map(|dt| now >= dt).unwrap_or(false)
                        })
                        .map(|t| t.id)
                        .collect()
                };

                for id in due_ids {
                    let _ = engine.resume_task(id).await;
                }
            }
        });
    }

    pub async fn get_config(&self) -> OpenDmConfig {
        self.config.read().await.clone()
    }

    pub async fn update_config(&self, new_cfg: OpenDmConfig) -> Result<ToolStatus> {
        let tools = config::initialize_environment(&new_cfg).await?;
        config::save_config_at(&new_cfg, &self.config_path).await?;
        let new_sem = Arc::new(Semaphore::new(new_cfg.max_concurrent_downloads.max(1)));
        *self.queue_semaphore.write().await = new_sem;
        *self.config.write().await = new_cfg;
        *self.tool_status.write().await = tools.clone();
        Ok(tools)
    }

    pub async fn get_tool_status(&self) -> ToolStatus {
        self.tool_status.read().await.clone()
    }

    /// Stage 3: Type de Contenu (Probe URL before starting)
    pub async fn probe(&self, url: &str) -> Result<ProbeResult> {
        self.probe_with_headers(url, None, None, None).await
    }

    pub async fn probe_with_headers(
        &self,
        url: &str,
        referrer: Option<&str>,
        user_agent: Option<&str>,
        cookies: Option<&str>,
    ) -> Result<ProbeResult> {
        let cfg = self.config.read().await.clone();
        detector::probe_url_with_headers(&self.client, url, &cfg, referrer, user_agent, cookies)
            .await
    }

    /// Queues an intercepted URL from the browser extension so the UI opens Step 2 ("Info sur fichier téléchargé").
    pub async fn enqueue_pending_intercept(
        &self,
        req: StartDownloadRequest,
    ) -> Result<PendingIntercept> {
        let mut probe = self
            .probe_with_headers(
                &req.url,
                req.referrer.as_deref(),
                req.user_agent.as_deref(),
                req.cookies.as_deref(),
            )
            .await?;

        if detector::is_generic_filename(&probe.filename) {
            if let Some(hint) = req
                .title_hint
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let ext = std::path::Path::new(&probe.filename)
                    .extension()
                    .and_then(|e| e.to_str())
                    .unwrap_or("mp4");
                probe.filename = format!("{}.{ext}", detector::sanitize_filename(hint));
                if probe.title.is_none() {
                    probe.title = Some(hint.to_string());
                }
            }
        }

        let item = PendingIntercept {
            id: Uuid::new_v4(),
            url: req.url,
            filename: req.filename.or_else(|| Some(probe.filename.clone())),
            format_id: req.format_id,
            target_container: req.target_container,
            referrer: req.referrer,
            user_agent: req.user_agent,
            cookies: req.cookies,
            probe,
            created_at: Utc::now(),
        };
        self.pending_intercepts.write().await.push_back(item.clone());
        Ok(item)
    }

    pub async fn take_pending_intercept(&self) -> Option<PendingIntercept> {
        self.pending_intercepts.write().await.pop_front()
    }

    pub async fn list_tasks(&self) -> Vec<DownloadTask> {
        let map = self.tasks.read().await;
        let mut list: Vec<DownloadTask> = map.values().cloned().collect();
        list.sort_by(|a, b| b.created_at.cmp(&a.created_at));
        list
    }

    pub async fn get_task(&self, id: Uuid) -> Option<DownloadTask> {
        self.tasks.read().await.get(&id).cloned()
    }

    /// Starts (or schedules/queues) the 6-stage OpenDM download pipeline.
    /// Inserts the task immediately so the UI shows activity right away, then probes & downloads asynchronously.
    pub async fn start_download(&self, req: StartDownloadRequest) -> Result<DownloadTask> {
        let cfg = self.config.read().await.clone();
        let output_dir = req
            .output_dir
            .clone()
            .map(PathBuf::from)
            .unwrap_or_else(|| PathBuf::from(&cfg.download_dir));
        tokio::fs::create_dir_all(&output_dir).await?;

        let explicit_filename = req
            .filename
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !detector::is_generic_filename(s))
            .map(|s| adjust_extension_if_needed(&detector::sanitize_filename(s), req.target_container.as_deref()));

        let has_explicit_filename = explicit_filename.is_some();

        let initial_filename = if let Some(ref f) = explicit_filename {
            f.clone()
        } else if let Some(hint) = req
            .title_hint
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            adjust_extension_if_needed(
                &format!("{}.mp4", detector::sanitize_filename(hint)),
                req.target_container.as_deref(),
            )
        } else {
            let url_guess = url::Url::parse(&req.url)
                .ok()
                .and_then(|u| {
                    u.path_segments()?
                        .next_back()
                        .map(str::trim)
                        .filter(|s| !s.is_empty() && *s != "/")
                        .map(detector::sanitize_filename)
                })
                .unwrap_or_else(|| "video.mp4".to_string());
            adjust_extension_if_needed(&url_guess, req.target_container.as_deref())
        };

        let output_path = postprocess::unique_output_path(&output_dir, &initial_filename);
        let is_stream = req.format_id.is_some() || detector::is_streaming_url(&req.url);
        let initial_ct = if is_stream {
            ContentType::StreamingVideo
        } else {
            ContentType::StandardFile
        };
        let category = detector::categorize_filename(&initial_filename, &initial_ct);
        let segments = req.segments.unwrap_or(cfg.default_segments).max(1);

        let is_scheduled = req
            .scheduled_at
            .map(|dt| dt > Utc::now())
            .unwrap_or(false);

        let initial_stage = if is_scheduled {
            DownloadStage::Scheduled
        } else if is_stream {
            DownloadStage::ProcessingStream
        } else {
            DownloadStage::DetectingContent
        };

        let id = Uuid::new_v4();
        let now = Utc::now();
        let task = DownloadTask {
            id,
            url: req.url.clone(),
            filename: initial_filename,
            output_path: output_path.to_string_lossy().to_string(),
            content_type: initial_ct,
            category,
            stage: initial_stage,
            total_bytes: None,
            downloaded_bytes: 0,
            speed_bps: 0,
            eta_seconds: None,
            segments,
            supports_ranges: false,
            segment_progress: vec![],
            selected_format: req.format_id.clone(),
            target_container: req.target_container.clone(),
            scheduled_at: req.scheduled_at,
            sha256: None,
            referrer: req.referrer.clone(),
            user_agent: req.user_agent.clone(),
            cookies: req.cookies.clone(),
            download_subtitles: req.download_subtitles,
            progress_pct: Some(0.0),
            status_text: if !is_scheduled && is_stream {
                Some("Connexion à la source…".to_string())
            } else {
                None
            },
            error: None,
            created_at: now,
            updated_at: now,
        };

        self.tasks.write().await.insert(id, task.clone());
        let _ = self.history.upsert(&task);

        if !is_scheduled {
            let (cancel_tx, cancel_rx) = watch::channel(false);
            self.cancel_tokens.write().await.insert(id, cancel_tx);

            let engine = self.clone();
            let title_hint = req.title_hint.clone();
            tokio::spawn(async move {
                engine
                    .enqueue_and_run_url(id, output_dir, has_explicit_filename, title_hint, cancel_rx)
                    .await;
            });
        }

        Ok(task)
    }

    async fn enqueue_and_run_url(
        &self,
        id: Uuid,
        output_dir: PathBuf,
        has_explicit_filename: bool,
        title_hint: Option<String>,
        cancel_rx: watch::Receiver<bool>,
    ) {
        let sem = self.queue_semaphore.read().await.clone();
        let permit = match sem.acquire_owned().await {
            Ok(p) => p,
            Err(_) => return,
        };

        if self.is_paused_or_canceled(id).await {
            drop(permit);
            return;
        }

        let snapshot = match self.get_task(id).await {
            Some(t) => t,
            None => {
                drop(permit);
                return;
            }
        };

        let probe = if snapshot.content_type == ContentType::StreamingVideo {
            ProbeResult {
                url: snapshot.url.clone(),
                filename: snapshot.filename.clone(),
                content_type: ContentType::StreamingVideo,
                mime_type: Some("video/mp4".to_string()),
                total_bytes: None,
                supports_ranges: false,
                title: title_hint.clone(),
                thumbnail: None,
                duration_seconds: None,
                formats: vec![],
            }
        } else {
            self.set_stage(id, DownloadStage::DetectingContent).await;
            match self
                .probe_with_headers(
                    &snapshot.url,
                    snapshot.referrer.as_deref(),
                    snapshot.user_agent.as_deref(),
                    snapshot.cookies.as_deref(),
                )
                .await
            {
                Ok(p) => p,
                Err(e) => {
                    if !self.is_paused_or_canceled(id).await {
                        self.fail_task(id, e.to_string()).await;
                    }
                    drop(permit);
                    return;
                }
            }
        };

        if self.is_paused_or_canceled(id).await {
            drop(permit);
            return;
        }

        let target_container = snapshot.target_container.as_deref();
        let resolved_filename = if has_explicit_filename {
            snapshot.filename.clone()
        } else if probe.title.is_some()
            && !probe.filename.trim().is_empty()
            && !detector::is_generic_filename(&probe.filename)
        {
            adjust_extension_if_needed(&probe.filename, target_container)
        } else if let Some(hint) = title_hint
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            adjust_extension_if_needed(
                &format!("{}.mp4", detector::sanitize_filename(hint)),
                target_container,
            )
        } else if !detector::is_generic_filename(&probe.filename)
            || probe.content_type == ContentType::StandardFile
        {
            adjust_extension_if_needed(&probe.filename, target_container)
        } else {
            snapshot.filename.clone()
        };

        let output_path = postprocess::unique_output_path(&output_dir, &resolved_filename);
        let category = detector::categorize_filename(&resolved_filename, &probe.content_type);

        {
            let mut tasks = self.tasks.write().await;
            if let Some(t) = tasks.get_mut(&id) {
                t.filename = resolved_filename;
                t.output_path = output_path.to_string_lossy().to_string();
                t.content_type = probe.content_type.clone();
                t.category = category;
                if probe.total_bytes.is_some() {
                    t.total_bytes = probe.total_bytes;
                }
                t.supports_ranges = probe.supports_ranges;
                t.updated_at = Utc::now();
                let _ = self.history.upsert(t);
            }
        }

        self.run_pipeline(id, probe, output_path, has_explicit_filename, cancel_rx)
            .await;
        drop(permit);
    }

    async fn run_pipeline(
        &self,
        id: Uuid,
        probe: ProbeResult,
        output_path: PathBuf,
        has_explicit_filename: bool,
        cancel_rx: watch::Receiver<bool>,
    ) {
        let cfg = self.config.read().await.clone();
        let task_snapshot = match self.get_task(id).await {
            Some(t) => t,
            None => return,
        };

        match probe.content_type {
            ContentType::StandardFile => {
                self.set_stage(id, DownloadStage::DownloadingFile).await;
                let temp_prefix = PathBuf::from(&cfg.temp_dir).join(id.to_string());
                let req_headers = downloader::RequestHeaders {
                    referrer: task_snapshot.referrer.clone(),
                    user_agent: task_snapshot.user_agent.clone(),
                    cookies: task_snapshot.cookies.clone(),
                };

                let engine_cb = self.clone();
                let dl_res = downloader::download_standard_file(
                    &self.client,
                    &probe.url,
                    &temp_prefix,
                    probe.total_bytes,
                    probe.supports_ranges,
                    task_snapshot.segments,
                    cfg.bandwidth_limit_kbps,
                    req_headers,
                    cancel_rx,
                    move |downloaded, total, speed, segs| {
                        let engine_inner = engine_cb.clone();
                        tokio::spawn(async move {
                            engine_inner
                                .update_progress(id, downloaded, total, speed, Some(segs))
                                .await;
                        });
                    },
                )
                .await;

                match dl_res {
                    Ok(part_paths) => {
                        self.set_stage(id, DownloadStage::AssemblingAndMuxing).await;
                        if let Err(e) = muxer::assemble_parts(&part_paths, &output_path).await {
                            self.fail_task(id, e.to_string()).await;
                            return;
                        }

                        self.set_stage(id, DownloadStage::PostProcessing).await;
                        match postprocess::finalize_download(&part_paths, &output_path).await {
                            Ok(final_size) => {
                                #[cfg(target_os = "android")]
                                {
                                    let _ = self
                                        .client
                                        .post("http://127.0.0.1:45679/export")
                                        .json(&serde_json::json!({
                                            "path": output_path.to_string_lossy()
                                        }))
                                        .timeout(std::time::Duration::from_secs(10))
                                        .send()
                                        .await;
                                }
                                let sha = postprocess::compute_sha256(&output_path).await.ok();
                                self.complete_task(id, final_size, sha).await;
                            }
                            Err(e) => self.fail_task(id, e.to_string()).await,
                        }
                    }
                    Err(e) => {
                        if self.is_paused_or_canceled(id).await {
                            return;
                        }
                        self.fail_task(id, e.to_string()).await;
                    }
                }
            }
            ContentType::StreamingVideo => {
                self.set_stage(id, DownloadStage::ProcessingStream).await;
                let engine_cb = self.clone();
                let last_final_path: Arc<std::sync::Mutex<Option<PathBuf>>> =
                    Arc::new(std::sync::Mutex::new(None));
                let last_final_path_cb = last_final_path.clone();

                let res = streaming::download_stream(
                    &probe.url,
                    &output_path,
                    task_snapshot.selected_format.as_deref(),
                    task_snapshot.target_container.as_deref(),
                    task_snapshot.referrer.as_deref(),
                    task_snapshot.user_agent.as_deref(),
                    task_snapshot.cookies.as_deref(),
                    task_snapshot.download_subtitles,
                    &cfg,
                    cancel_rx,
                    move |sp| {
                        if let Some(ref fp) = sp.final_path {
                            if let Ok(mut guard) = last_final_path_cb.lock() {
                                *guard = Some(PathBuf::from(fp));
                            }
                        }
                        let engine_inner = engine_cb.clone();
                        tokio::spawn(async move {
                            engine_inner
                                .update_stream_progress(id, sp, has_explicit_filename)
                                .await;
                        });
                    },
                )
                .await;

                match res {
                    Ok(()) => {
                        self.set_stage(id, DownloadStage::PostProcessing).await;
                        let actual_path = last_final_path
                            .lock()
                            .ok()
                            .and_then(|g| g.clone())
                            .unwrap_or_else(|| output_path.clone());

                        {
                            let mut tasks = self.tasks.write().await;
                            if let Some(t) = tasks.get_mut(&id) {
                                t.output_path = actual_path.to_string_lossy().to_string();
                                if let Some(fname) = actual_path.file_name().and_then(|s| s.to_str()) {
                                    if !detector::is_generic_filename(fname)
                                        || actual_path != output_path
                                    {
                                        t.filename = fname.to_string();
                                    }
                                }
                                let _ = self.history.upsert(t);
                            }
                        }

                        let final_size = tokio::fs::metadata(&actual_path)
                            .await
                            .map(|m| m.len())
                            .unwrap_or(0);
                        let sha = postprocess::compute_sha256(&actual_path).await.ok();
                        self.complete_task(id, final_size, sha).await;
                    }
                    Err(e) => {
                        if self.is_paused_or_canceled(id).await {
                            return;
                        }
                        self.fail_task(id, e.to_string()).await;
                    }
                }
            }
        }
    }

    pub async fn pause_task(&self, id: Uuid) -> Result<()> {
        if let Some(tx) = self.cancel_tokens.read().await.get(&id) {
            let _ = tx.send(true);
        }
        let mut tasks = self.tasks.write().await;
        let task = tasks.get_mut(&id).ok_or_else(|| anyhow!("Tâche introuvable"))?;
        task.stage = DownloadStage::Paused;
        task.speed_bps = 0;
        task.eta_seconds = None;
        task.status_text = None;
        task.updated_at = Utc::now();
        let _ = self.history.upsert(task);
        Ok(())
    }

    /// Pauses all active/queued downloads (used by Wi-Fi only / Battery saver monitors).
    pub async fn pause_all_active(&self) -> usize {
        let active_ids: Vec<Uuid> = {
            let tasks = self.tasks.read().await;
            tasks
                .values()
                .filter(|t| {
                    matches!(
                        t.stage,
                        DownloadStage::Queued
                            | DownloadStage::DetectingContent
                            | DownloadStage::DownloadingFile
                            | DownloadStage::ProcessingStream
                    )
                })
                .map(|t| t.id)
                .collect()
        };
        let count = active_ids.len();
        for id in active_ids {
            let _ = self.pause_task(id).await;
        }
        count
    }

    pub async fn resume_task(&self, id: Uuid) -> Result<DownloadTask> {
        let cfg = self.config.read().await.clone();
        let existing = self
            .get_task(id)
            .await
            .ok_or_else(|| anyhow!("Tâche introuvable"))?;

        #[cfg(target_os = "android")]
        let output_dir = PathBuf::from(&cfg.download_dir);
        #[cfg(not(target_os = "android"))]
        let output_dir = PathBuf::from(&existing.output_path)
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| PathBuf::from(&cfg.download_dir));
        let _ = tokio::fs::create_dir_all(&output_dir).await;
        let has_explicit_filename = !detector::is_generic_filename(&existing.filename);
        let title_hint = if has_explicit_filename {
            std::path::Path::new(&existing.filename)
                .file_stem()
                .and_then(|s| s.to_str())
                .map(|s| s.to_string())
        } else {
            None
        };

        let (cancel_tx, cancel_rx) = watch::channel(false);
        self.cancel_tokens.write().await.insert(id, cancel_tx);

        let is_stream = existing.content_type == ContentType::StreamingVideo
            || existing.selected_format.is_some()
            || detector::is_streaming_url(&existing.url);

        {
            let mut tasks = self.tasks.write().await;
            if let Some(t) = tasks.get_mut(&id) {
                t.error = None;
                t.scheduled_at = None;
                t.downloaded_bytes = 0;
                t.speed_bps = 0;
                t.eta_seconds = None;
                t.progress_pct = Some(0.0);
                t.status_text = Some("Reprise du téléchargement…".to_string());
                t.stage = if is_stream {
                    DownloadStage::ProcessingStream
                } else {
                    DownloadStage::DetectingContent
                };
                t.updated_at = Utc::now();
                let _ = self.history.upsert(t);
            }
        }

        let engine = self.clone();
        tokio::spawn(async move {
            engine
                .enqueue_and_run_url(id, output_dir, has_explicit_filename, title_hint, cancel_rx)
                .await;
        });

        self.get_task(id)
            .await
            .ok_or_else(|| anyhow!("Tâche introuvable après reprise"))
    }

    pub async fn remove_task(&self, id: Uuid) -> Result<()> {
        if let Some(tx) = self.cancel_tokens.write().await.remove(&id) {
            let _ = tx.send(true);
        }
        self.tasks.write().await.remove(&id);
        let _ = self.history.delete(id);
        Ok(())
    }

    async fn is_paused_or_canceled(&self, id: Uuid) -> bool {
        self.tasks
            .read()
            .await
            .get(&id)
            .map(|t| matches!(t.stage, DownloadStage::Paused | DownloadStage::Canceled))
            .unwrap_or(true)
    }

    async fn set_stage(&self, id: Uuid, stage: DownloadStage) {
        if let Some(t) = self.tasks.write().await.get_mut(&id) {
            t.stage = stage;
            t.updated_at = Utc::now();
            let _ = self.history.upsert(t);
        }
    }

    async fn update_progress(
        &self,
        id: Uuid,
        downloaded: u64,
        total: Option<u64>,
        speed_bps: u64,
        segs: Option<Vec<models::SegmentProgress>>,
    ) {
        if let Some(t) = self.tasks.write().await.get_mut(&id) {
            if matches!(
                t.stage,
                DownloadStage::Paused | DownloadStage::Completed | DownloadStage::Canceled
            ) {
                return;
            }
            t.downloaded_bytes = downloaded;
            if let Some(tot) = total {
                t.total_bytes = Some(tot);
            }
            if let Some(s) = segs {
                t.segment_progress = s;
            }
            t.speed_bps = speed_bps;
            t.progress_pct = match t.total_bytes {
                Some(tot) if tot > 0 => {
                    Some(((downloaded as f64 / tot as f64) * 100.0).clamp(0.0, 100.0) as f32)
                }
                _ => None,
            };
            t.eta_seconds = match (t.total_bytes, speed_bps) {
                (Some(tot), spd) if spd > 0 && tot > downloaded => Some((tot - downloaded) / spd),
                _ => None,
            };
            t.updated_at = Utc::now();
        }
    }

    async fn update_stream_progress(
        &self,
        id: Uuid,
        sp: streaming::StreamProgress,
        has_explicit_filename: bool,
    ) {
        if let Some(t) = self.tasks.write().await.get_mut(&id) {
            if matches!(
                t.stage,
                DownloadStage::Paused | DownloadStage::Completed | DownloadStage::Canceled
            ) {
                return;
            }
            t.stage = if sp.muxing {
                DownloadStage::AssemblingAndMuxing
            } else {
                DownloadStage::ProcessingStream
            };
            t.downloaded_bytes = sp.downloaded_bytes;
            if let Some(tot) = sp.total_bytes {
                t.total_bytes = Some(tot);
            }
            t.speed_bps = sp.speed_bps;
            if let Some(pct) = sp.progress_pct {
                t.progress_pct = Some(pct.clamp(0.0, 100.0));
            }
            if sp.eta_seconds.is_some() {
                t.eta_seconds = sp.eta_seconds;
            } else if let (Some(tot), spd) = (t.total_bytes, sp.speed_bps) {
                if spd > 0 && tot > sp.downloaded_bytes {
                    t.eta_seconds = Some((tot - sp.downloaded_bytes) / spd);
                }
            }
            t.status_text = sp.status_text;
            if !has_explicit_filename && detector::is_generic_filename(&t.filename) {
                if let Some(title) = sp.resolved_title.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    let ext = std::path::Path::new(&t.filename)
                        .extension()
                        .and_then(|e| e.to_str())
                        .unwrap_or("mp4");
                    let candidate = format!("{}.{ext}", detector::sanitize_filename(title));
                    t.filename = adjust_extension_if_needed(&candidate, t.target_container.as_deref());
                }
            }
            t.updated_at = Utc::now();
        }
    }

    async fn complete_task(&self, id: Uuid, final_size: u64, sha256: Option<String>) {
        if let Some(t) = self.tasks.write().await.get_mut(&id) {
            t.stage = DownloadStage::Completed;
            t.downloaded_bytes = final_size;
            if t.total_bytes.is_none() || final_size > 0 {
                t.total_bytes = Some(final_size);
            }
            t.progress_pct = Some(100.0);
            t.status_text = None;
            t.sha256 = sha256;
            t.speed_bps = 0;
            t.eta_seconds = Some(0);
            t.updated_at = Utc::now();
            let _ = self.history.upsert(t);
        }
        self.cancel_tokens.write().await.remove(&id);
    }

    async fn fail_task(&self, id: Uuid, msg: String) {
        if let Some(t) = self.tasks.write().await.get_mut(&id) {
            t.stage = DownloadStage::Failed;
            t.speed_bps = 0;
            t.eta_seconds = None;
            t.status_text = None;
            t.error = Some(msg);
            t.updated_at = Utc::now();
            let _ = self.history.upsert(t);
        }
        self.cancel_tokens.write().await.remove(&id);
    }
}

fn adjust_extension_if_needed(filename: &str, target_container: Option<&str>) -> String {
    match target_container {
        Some(ext) if !ext.is_empty() => {
            let stem = std::path::Path::new(filename)
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or(filename);
            format!("{stem}.{ext}")
        }
        _ => filename.to_string(),
    }
}
