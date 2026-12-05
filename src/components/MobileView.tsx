import React, { useEffect, useRef, useState } from "react";
import {
  ArrowDown,
  ArrowRight,
  Bookmark,
  Copy,
  Folder,
  HelpCircle,
  History,
  Layers,
  Lock,
  MoreVertical,
  Pause,
  Play,
  Plus,
  RefreshCw,
  RotateCcw,
  HardDrive,
  Settings,
  Share2,
  Smartphone,
  Trash2,
  X,
} from "lucide-react";
import { api } from "../api";
import type { DownloadTask, OpenDmConfig, ProbeResult } from "../types";

interface Props {
  tasks: DownloadTask[];
  config: OpenDmConfig | null;
  privateIds: string[];
  onTogglePrivate: (id: string) => void;
  onOpenVault: () => void;
  onOpenSettings: () => void;
  onOpenWorkflowConfirm: (probe: ProbeResult, url: string, formatId?: string, ext?: string) => void;
  onOpenTaskModal: (task: DownloadTask) => void;
  onRefresh: () => void;
}

type MobileTab = "onglet" | "progression" | "termine";

const PORTALS = [
  { name: "YouTube", url: "https://www.youtube.com", color: "#ef4444", letter: "YT" },
  { name: "Vimeo", url: "https://vimeo.com", color: "#0ea5e9", letter: "V" },
  { name: "Daily", url: "https://www.dailymotion.com", color: "#2563eb", letter: "d" },
  { name: "TikTok", url: "https://www.tiktok.com", color: "#111827", letter: "T" },
];

const RUNNING_STAGES = new Set([
  "initializing",
  "queued",
  "detecting_content",
  "downloading_file",
  "processing_stream",
  "assembling_and_muxing",
  "post_processing",
]);

function formatBytes(bytes?: number | null): string {
  if (bytes == null || bytes === 0) return "—";
  const units = ["o", "Ko", "Mo", "Go"];
  let val = bytes;
  let i = 0;
  while (val >= 1024 && i < units.length - 1) {
    val /= 1024;
    i++;
  }
  return `${val.toFixed(i === 0 ? 0 : 1)} ${units[i]}`;
}

function formatMobileEta(sec?: number | null): string {
  if (sec == null || sec <= 0) return "";
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return m > 0 ? `${m}m ${s}s` : `${s}s`;
}

function taskPct(t: DownloadTask): number {
  if (t.stage === "completed") return 100;
  if (t.progress_pct != null && t.progress_pct > 0) {
    return Math.min(100, Math.round(t.progress_pct));
  }
  if (t.total_bytes && t.total_bytes > 0) {
    return Math.min(100, Math.round((t.downloaded_bytes / t.total_bytes) * 100));
  }
  return 0;
}

function mobileStageText(t: DownloadTask, pct: number): string {
  switch (t.stage) {
    case "initializing":
    case "queued":
      return "En file d'attente…";
    case "detecting_content":
      return t.status_text || "Analyse de la vidéo…";
    case "downloading_file":
    case "processing_stream":
      if (pct > 0) return `Téléchargement • ${pct}%`;
      if (t.downloaded_bytes > 0) return "Téléchargement en cours…";
      return t.status_text || "Démarrage du téléchargement…";
    case "assembling_and_muxing":
      return t.status_text || "Conversion / Assemblage FFmpeg…";
    case "post_processing":
      return "Finalisation…";
    case "paused":
      return "En pause";
    case "failed":
      return "Échec du téléchargement";
    case "scheduled":
      return "Planifié";
    case "canceled":
      return "Annulé";
    case "intercepted":
      return "Intercepté";
    case "completed":
      return "Terminé";
    default:
      return t.stage;
  }
}

export const MobileView: React.FC<Props> = ({
  tasks,
  config,
  privateIds,
  onTogglePrivate,
  onOpenVault,
  onOpenSettings,
  onOpenWorkflowConfirm,
  onOpenTaskModal,
  onRefresh,
}) => {
  const [tab, setTab] = useState<MobileTab>("onglet");
  const [urlInput, setUrlInput] = useState("");
  const [urlEdited, setUrlEdited] = useState(true);
  const [probing, setProbing] = useState(false);
  const [probe, setProbe] = useState<ProbeResult | null>(null);
  const [showFoundMenu, setShowFoundMenu] = useState(false);
  const [showBrowserMenu, setShowBrowserMenu] = useState(false);
  const [showHelp, setShowHelp] = useState(false);
  const [storageTarget, setStorageTarget] = useState<"phone" | "sd">("phone");
  const [bookmarks, setBookmarks] = useState<string[]>(() => {
    try {
      return JSON.parse(localStorage.getItem("opendm-bookmarks") || "[]");
    } catch {
      return [];
    }
  });
  const [error, setError] = useState<string | null>(null);

  const seenTaskIds = useRef<Set<string> | null>(null);
  useEffect(() => {
    if (seenTaskIds.current === null) {
      seenTaskIds.current = new Set(tasks.map((t) => t.id));
      return;
    }
    const hasNewActive = tasks.some(
      (t) =>
        !seenTaskIds.current!.has(t.id) &&
        !["completed", "failed", "paused", "canceled", "scheduled"].includes(t.stage)
    );
    tasks.forEach((t) => seenTaskIds.current!.add(t.id));
    if (hasNewActive) {
      setTab("progression");
    }
  }, [tasks]);

  const activeTasks = tasks.filter((t) => t.stage !== "completed");
  const runningTasks = tasks.filter((t) => RUNNING_STAGES.has(t.stage));
  const completedTasks = tasks.filter(
    (t) => t.stage === "completed" && !privateIds.includes(t.id)
  );

  const normalizeToUrl = (raw: string): string => {
    const trimmed = raw.trim();
    if (/^https?:\/\//i.test(trimmed)) return trimmed;
    const embedded = trimmed.match(/https?:\/\/\S+/i);
    if (embedded) return embedded[0];
    if (/^[^\s]+\.[^\s]{2,}/.test(trimmed)) return `https://${trimmed}`;
    return `https://www.google.com/search?q=${encodeURIComponent(trimmed)}`;
  };

  const isVideoLikeUrl = (u: string): boolean =>
    /(youtube\.com\/(watch|shorts\/|live\/)|youtu\.be\/|tiktok\.com\/.*\/video\/|vm\.tiktok\.com\/|vimeo\.com\/\d+|dailymotion\.com\/video\/|dai\.ly\/|instagram\.com\/(reel|reels|p|tv)\/|(twitter|x)\.com\/[^/]+\/status\/|facebook\.com\/.*(videos|watch|reel)|fb\.watch\/|twitch\.tv\/videos\/|reddit\.com\/r\/[^/]+\/comments\/|\.(mp4|m3u8|mpd|webm|mov|mkv)(\?|$))/i.test(
      u
    );

  const openIntegratedBrowser = async (targetUrl?: string) => {
    const raw = (targetUrl ?? urlInput).trim();
    if (!raw) return;
    const finalUrl = normalizeToUrl(raw);
    setUrlInput(finalUrl);
    setUrlEdited(false);
    setError(null);
    const videoLink = isVideoLikeUrl(finalUrl);
    if (/android/i.test(navigator.userAgent)) {
      const opened = await api.openNativeBrowser(finalUrl);
      if (opened) {
        // Lien direct vers une vidéo : on lance aussi l'analyse dans l'appli
        // pour afficher immédiatement la carte « Vidéo trouvée ».
        if (videoLink) void handleAnalyze(finalUrl);
        return;
      }
    }
    await handleAnalyze(finalUrl);
  };

  const handleAnalyze = async (targetUrl?: string) => {
    const raw = (targetUrl ?? urlInput).trim();
    if (!raw) return;
    const u = normalizeToUrl(raw);
    setUrlInput(u);
    setError(null);
    setProbing(true);
    try {
      const res = await api.probeUrl(u);
      setProbe(res);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setProbing(false);
    }
  };

  const quickStartBest = async () => {
    if (!probe) return;
    await api.startDownload({
      url: probe.url,
      filename: probe.filename,
      output_dir:
        storageTarget === "sd" && config?.download_dir
          ? `${config.download_dir}/SD`
          : config?.download_dir,
      segments: config?.default_segments ?? 8,
      title_hint: probe.title ?? undefined,
    });
    setShowFoundMenu(false);
    onRefresh();
    setTab("progression");
  };

  return (
    <div
      style={{
        display: "flex",
        flexDirection: "column",
        flex: 1,
        minHeight: 0,
        background: "var(--bg)",
      }}
    >
      {/* Top Mobile Bar */}
      <div
        style={{
          display: "flex",
          alignItems: "center",
          gap: 8,
          padding: "10px 12px",
          background: "var(--bg-panel)",
          borderBottom: "1px solid var(--border)",
          position: "relative",
        }}
      >
        <input
          className="input"
          placeholder="Rechercher ou inscrire l'URL..."
          value={urlInput}
          onChange={(e) => {
            setUrlInput(e.target.value);
            setUrlEdited(true);
          }}
          onKeyDown={(e) => {
            if (e.key === "Enter") openIntegratedBrowser();
          }}
        />
        {urlEdited || !urlInput.trim() ? (
          <button
            className="btn btn-primary"
            onClick={() => openIntegratedBrowser()}
            disabled={!urlInput.trim()}
            title="Aller vers le site"
            aria-label="Aller vers le site"
          >
            <ArrowRight size={15} />
          </button>
        ) : (
          <button
            className="btn btn-primary"
            onClick={() => handleAnalyze()}
            disabled={probing || !urlInput.trim()}
            title="Actualiser / Analyser"
            aria-label="Actualiser / Analyser"
          >
            <RefreshCw size={15} className={probing ? "spin" : ""} />
          </button>
        )}
        <button
          className="btn btn-icon"
          onClick={() => setShowBrowserMenu((v) => !v)}
          aria-label="Menu"
        >
          <MoreVertical size={16} />
        </button>

        {showBrowserMenu && (
          <div
            style={{
              position: "absolute",
              right: 12,
              top: 52,
              width: 210,
              background: "var(--bg-panel)",
              border: "1px solid var(--border)",
              borderRadius: 10,
              padding: 6,
              zIndex: 40,
              boxShadow: "0 10px 25px rgba(0,0,0,0.4)",
              display: "flex",
              flexDirection: "column",
              gap: 4,
            }}
          >
            <button
              className="cat-item"
              onClick={() => {
                setUrlInput("");
                setProbe(null);
                setShowBrowserMenu(false);
              }}
            >
              <span className="cat-left">
                <Plus size={14} /> Nouvel onglet
              </span>
            </button>
            <button
              className="cat-item"
              onClick={() => {
                if (urlInput) navigator.clipboard?.writeText(urlInput);
                setShowBrowserMenu(false);
              }}
            >
              <span className="cat-left">
                <Copy size={14} /> Copier l'adresse
              </span>
            </button>
            <button
              className="cat-item"
              onClick={() => {
                if (urlInput && !bookmarks.includes(urlInput)) {
                  const next = [urlInput, ...bookmarks].slice(0, 10);
                  setBookmarks(next);
                  localStorage.setItem("opendm-bookmarks", JSON.stringify(next));
                }
                setShowBrowserMenu(false);
              }}
            >
              <span className="cat-left">
                <Bookmark size={14} /> Ajouter aux favoris
              </span>
            </button>
            <button
              className="cat-item"
              onClick={() => {
                if (navigator.share && urlInput) {
                  navigator.share({ url: urlInput }).catch(() => {});
                }
                setShowBrowserMenu(false);
              }}
            >
              <span className="cat-left">
                <Share2 size={14} /> Partager
              </span>
            </button>
            <button
              className="cat-item"
              onClick={() => {
                setTab("termine");
                setShowBrowserMenu(false);
              }}
            >
              <span className="cat-left">
                <History size={14} /> Historique
              </span>
            </button>
            <button
              className="cat-item"
              onClick={() => {
                setShowBrowserMenu(false);
                onOpenSettings();
              }}
            >
              <span className="cat-left">
                <Settings size={14} /> Paramètres
              </span>
            </button>
          </div>
        )}
      </div>

      {/* Live Active Download Banner */}
      {runningTasks.length > 0 && tab !== "progression" && (() => {
        const first = runningTasks[0];
        const firstPct = taskPct(first);
        return (
          <div
            onClick={() => setTab("progression")}
            style={{
              background: "var(--rail-active)",
              borderBottom: "1px solid var(--accent)",
              padding: "8px 12px",
              display: "flex",
              flexDirection: "column",
              gap: 6,
              cursor: "pointer",
            }}
          >
            <div className="row" style={{ justifyContent: "space-between", fontSize: 12 }}>
              <span
                style={{
                  fontWeight: 600,
                  color: "var(--text)",
                  overflow: "hidden",
                  textOverflow: "ellipsis",
                  whiteSpace: "nowrap",
                  flex: 1,
                }}
              >
                ⬇ Téléchargement en cours ({runningTasks.length}) : {first.filename} —{" "}
                {firstPct > 0
                  ? `${firstPct}%`
                  : first.downloaded_bytes > 0
                    ? formatBytes(first.downloaded_bytes)
                    : first.status_text || "Démarrage…"}
              </span>
              <button
                className="btn btn-primary"
                style={{ padding: "3px 10px", fontSize: 11 }}
                onClick={(e) => {
                  e.stopPropagation();
                  setTab("progression");
                }}
              >
                Voir
              </button>
            </div>
            <div className="progress-bar" style={{ marginBottom: 0 }}>
              <div
                className={`progress-fill ${
                  firstPct === 0 || first.stage === "assembling_and_muxing"
                    ? "indeterminate"
                    : ""
                }`}
                style={{ width: `${firstPct}%` }}
              />
            </div>
          </div>
        );
      })()}

      {/* Main Mobile Content */}
      <div
        style={{
          flex: 1,
          minHeight: 0,
          overflowY: "auto",
          overflowX: "hidden",
          overscrollBehavior: "none",
          padding: 14,
          position: "relative",
        }}
      >
        {tab === "onglet" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 16 }}>
            {/* Social / Video Portals */}
            <div
              style={{
                display: "grid",
                gridTemplateColumns: "repeat(4, 1fr)",
                gap: 10,
                textAlign: "center",
              }}
            >
              {PORTALS.map((p) => (
                <button
                  key={p.name}
                  className="btn"
                  style={{
                    flexDirection: "column",
                    padding: "10px 6px",
                    justifyContent: "center",
                  }}
                  onClick={() => {
                    const typed = urlInput.trim();
                    let portalTarget = p.url;
                    if (urlEdited && typed) {
                      if (/https?:\/\//i.test(typed) || /^[^\s]+\.[^\s]{2,}/.test(typed)) {
                        portalTarget = normalizeToUrl(typed);
                      } else {
                        const q = encodeURIComponent(typed);
                        if (p.name === "YouTube") {
                          portalTarget = `https://www.youtube.com/results?search_query=${q}`;
                        } else if (p.name === "TikTok") {
                          portalTarget = `https://www.tiktok.com/search?q=${q}`;
                        } else if (p.name === "Vimeo") {
                          portalTarget = `https://vimeo.com/search?q=${q}`;
                        } else if (p.name === "Daily") {
                          portalTarget = `https://www.dailymotion.com/search/${q}/videos`;
                        }
                      }
                    }
                    void openIntegratedBrowser(portalTarget);
                  }}
                >
                  <div
                    style={{
                      width: 36,
                      height: 36,
                      borderRadius: "50%",
                      background: p.color,
                      color: "#fff",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                      fontWeight: 800,
                    }}
                  >
                    {p.letter}
                  </div>
                  <span style={{ fontSize: 11 }}>{p.name}</span>
                </button>
              ))}
            </div>

            <button
              className="btn btn-primary"
              style={{ justifyContent: "center" }}
              onClick={() => setShowHelp((v) => !v)}
            >
              <HelpCircle size={15} />
              COMMENT TÉLÉCHARGER
            </button>

            {showHelp && (
              <div
                style={{
                  background: "var(--bg-panel)",
                  border: "1px solid var(--border)",
                  borderRadius: 10,
                  padding: 12,
                  fontSize: 12,
                  color: "var(--text-muted)",
                  lineHeight: 1.5,
                }}
              >
                1. Collez le lien d'une vidéo ou d'un fichier ci-dessus et appuyez sur Analyser.
                <br />
                2. Choisissez votre qualité (4K, 1080p, 720p, MP3) ou cliquez sur le bouton rouge <strong>↓</strong>.
                <br />
                3. Suivez la progression dans l'onglet <strong>Progression</strong> puis retrouvez vos fichiers dans <strong>Terminé</strong>.
              </div>
            )}

            {error && <div className="error-box">{error}</div>}

            {/* Quality / Video Detected Card */}
            {probe && (
              <div
                style={{
                  background: "var(--bg-panel)",
                  border: "1px solid var(--accent)",
                  borderRadius: 12,
                  padding: 14,
                  display: "flex",
                  flexDirection: "column",
                  gap: 10,
                }}
              >
                <div style={{ fontWeight: 700, fontSize: 14 }}>
                  {probe.title || probe.filename}
                </div>
                <div style={{ fontSize: 12, color: "var(--text-muted)" }}>
                  {probe.content_type === "streaming_video"
                    ? "Vidéo / Streaming détecté"
                    : `Fichier standard • ${formatBytes(probe.total_bytes)}`}
                </div>

                {probe.formats.length > 0 && (
                  <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
                    {probe.formats.slice(0, 6).map((f) => (
                      <button
                        key={f.format_id}
                        className="btn"
                        style={{ fontSize: 12, borderColor: "var(--accent)" }}
                        onClick={() =>
                          onOpenWorkflowConfirm(probe, probe.url, f.format_id, f.ext)
                        }
                      >
                        {f.resolution || f.ext.toUpperCase()}
                      </button>
                    ))}
                  </div>
                )}

                <button
                  className="btn btn-primary"
                  style={{ justifyContent: "center" }}
                  onClick={() => onOpenWorkflowConfirm(probe, probe.url)}
                >
                  Télécharger maintenant
                </button>
              </div>
            )}

            {bookmarks.length > 0 && (
              <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                <div className="sidebar-title">Favoris</div>
                {bookmarks.map((b) => (
                  <button
                    key={b}
                    className="btn"
                    style={{ justifyContent: "flex-start", fontSize: 12 }}
                    onClick={() => handleAnalyze(b)}
                  >
                    <Bookmark size={13} color="var(--accent)" />
                    <span
                      style={{
                        overflow: "hidden",
                        textOverflow: "ellipsis",
                        whiteSpace: "nowrap",
                      }}
                    >
                      {b}
                    </span>
                  </button>
                ))}
              </div>
            )}

            {/* Floating Red Download Button ("Vidéo trouvée") */}
            {probe && (
              <button
                onClick={() => setShowFoundMenu(true)}
                title="Vidéo trouvée"
                style={{
                  position: "fixed",
                  right: 20,
                  bottom: 84,
                  width: 56,
                  height: 56,
                  borderRadius: "50%",
                  background: "#ef4444",
                  color: "#fff",
                  border: "none",
                  boxShadow: "0 8px 24px rgba(239,68,68,0.5)",
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  cursor: "pointer",
                  zIndex: 35,
                }}
              >
                <ArrowDown size={26} />
              </button>
            )}
          </div>
        )}

        {tab === "progression" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            <div style={{ fontWeight: 700, fontSize: 15 }}>PROGRESSION</div>
            {activeTasks.length === 0 ? (
              <div style={{ color: "var(--text-muted)", fontSize: 13 }}>
                Aucun téléchargement en cours.
              </div>
            ) : (
              activeTasks.map((t) => {
                const pct = taskPct(t);
                const isRunning = RUNNING_STAGES.has(t.stage);
                const isIndeterminate =
                  isRunning && (pct === 0 || t.stage === "assembling_and_muxing");
                const etaStr = formatMobileEta(t.eta_seconds);
                const statusColor =
                  t.stage === "failed"
                    ? "var(--danger)"
                    : t.stage === "paused"
                      ? "var(--warning)"
                      : "var(--accent)";
                return (
                  <div
                    key={t.id}
                    onClick={() => onOpenTaskModal(t)}
                    style={{
                      background: "var(--bg-panel)",
                      border:
                        t.stage === "failed"
                          ? "1px solid var(--danger)"
                          : "1px solid var(--border)",
                      borderRadius: 10,
                      padding: 12,
                      display: "flex",
                      flexDirection: "column",
                      gap: 8,
                    }}
                  >
                    <div
                      className="row"
                      style={{ justifyContent: "space-between", alignItems: "flex-start" }}
                    >
                      <div
                        style={{
                          flex: 1,
                          fontWeight: 600,
                          fontSize: 13.5,
                          color: "var(--text)",
                          whiteSpace: "normal",
                          wordBreak: "break-word",
                          display: "-webkit-box",
                          WebkitLineClamp: 2,
                          WebkitBoxOrient: "vertical",
                          overflow: "hidden",
                        }}
                      >
                        {t.filename}
                      </div>
                      <button
                        className="btn btn-icon"
                        onClick={(e) => {
                          e.stopPropagation();
                          api.removeDownload(t.id);
                        }}
                      >
                        <X size={14} />
                      </button>
                    </div>
                    <div
                      className={`progress-bar ${
                        t.stage === "failed"
                          ? "failed"
                          : t.stage === "paused"
                            ? "paused"
                            : ""
                      }`}
                    >
                      <div
                        className={`progress-fill ${
                          t.stage === "failed"
                            ? "failed"
                            : t.stage === "paused"
                              ? "paused"
                              : isIndeterminate
                                ? "indeterminate"
                                : ""
                        }`}
                        style={{ width: `${pct}%` }}
                      />
                    </div>
                    <div
                      className="row"
                      style={{
                        justifyContent: "space-between",
                        fontSize: 12,
                        color: "var(--text-muted)",
                      }}
                    >
                      <span>
                        {t.downloaded_bytes > 0
                          ? t.total_bytes
                            ? `${formatBytes(t.downloaded_bytes)} / ${formatBytes(t.total_bytes)}`
                            : `${formatBytes(t.downloaded_bytes)} reçus`
                          : pct > 0
                            ? `${pct}%`
                            : t.stage === "failed"
                              ? "Interrompu"
                              : "Préparation…"}
                      </span>
                      <span style={{ color: statusColor, fontWeight: 600 }}>
                        {t.speed_bps > 0
                          ? `${formatBytes(t.speed_bps)}/s${etaStr ? ` • ${etaStr}` : ""}`
                          : mobileStageText(t, pct)}
                      </span>
                      <button
                        className="btn btn-icon"
                        onClick={(e) => {
                          e.stopPropagation();
                          if (t.stage === "paused" || t.stage === "failed") {
                            api.resumeDownload(t.id);
                          } else {
                            api.pauseDownload(t.id);
                          }
                        }}
                      >
                        {t.stage === "failed" ? (
                          <RotateCcw size={14} />
                        ) : t.stage === "paused" ? (
                          <Play size={14} />
                        ) : (
                          <Pause size={14} />
                        )}
                      </button>
                    </div>
                    {t.stage === "failed" && t.error && (
                      <div
                        className="error-box"
                        style={{
                          display: "flex",
                          alignItems: "center",
                          justifyContent: "space-between",
                          gap: 8,
                        }}
                        onClick={(e) => e.stopPropagation()}
                      >
                        <span
                          style={{
                            flex: 1,
                            overflow: "hidden",
                            textOverflow: "ellipsis",
                            whiteSpace: "nowrap",
                          }}
                        >
                          {t.error}
                        </span>
                        <button
                          className="btn btn-primary"
                          style={{ padding: "3px 8px", fontSize: 11 }}
                          onClick={() => api.resumeDownload(t.id)}
                        >
                          Réessayer
                        </button>
                      </div>
                    )}
                  </div>
                );
              })
            )}
          </div>
        )}

        {tab === "termine" && (
          <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
            <div className="row" style={{ justifyContent: "space-between" }}>
              <span style={{ fontWeight: 700, fontSize: 15 }}>TERMINÉ</span>
              <div className="row" style={{ gap: 6 }}>
                <button
                  className="btn"
                  style={{ fontSize: 12 }}
                  onClick={onOpenVault}
                  title="Vidéos Privées (PIN)"
                >
                  <Lock size={14} color="var(--warning)" />
                  Privé ({privateIds.length})
                </button>
              </div>
            </div>

            {/* Storage selector: Téléphone vs Carte SD */}
            <div className="row">
              <button
                className={`btn ${storageTarget === "phone" ? "btn-primary" : ""}`}
                style={{ flex: 1, justifyContent: "center", fontSize: 12 }}
                onClick={() => setStorageTarget("phone")}
              >
                <Smartphone size={14} /> Téléphone
              </button>
              <button
                className={`btn ${storageTarget === "sd" ? "btn-primary" : ""}`}
                style={{ flex: 1, justifyContent: "center", fontSize: 12 }}
                onClick={() => setStorageTarget("sd")}
              >
                <HardDrive size={14} /> Carte SD
              </button>
            </div>

            {completedTasks.length === 0 ? (
              <div style={{ color: "var(--text-muted)", fontSize: 13 }}>
                Aucun fichier terminé.
              </div>
            ) : (
              completedTasks.map((t) => (
                <div
                  key={t.id}
                  onClick={() => onOpenTaskModal(t)}
                  style={{
                    background: "var(--bg-panel)",
                    border: "1px solid var(--border)",
                    borderRadius: 10,
                    padding: 12,
                    display: "flex",
                    justifyContent: "space-between",
                    alignItems: "center",
                    gap: 8,
                  }}
                >
                  <div style={{ minWidth: 0, flex: 1 }}>
                    <div
                      style={{
                        fontWeight: 600,
                        fontSize: 13.5,
                        color: "var(--text)",
                        whiteSpace: "normal",
                        wordBreak: "break-word",
                        display: "-webkit-box",
                        WebkitLineClamp: 2,
                        WebkitBoxOrient: "vertical",
                        overflow: "hidden",
                      }}
                    >
                      {t.filename}
                    </div>
                    <div className="filename-sub">
                      {formatBytes(t.downloaded_bytes || t.total_bytes)} •{" "}
                      {/android/i.test(navigator.userAgent)
                        ? `Téléchargements/OpenDM/${t.filename}`
                        : t.output_path}
                    </div>
                  </div>
                  <div
                    className="row"
                    style={{ gap: 6 }}
                    onClick={(e) => e.stopPropagation()}
                  >
                    <button
                      className="btn btn-icon"
                      title="Lire (Lecteur intégré)"
                      onClick={async () => {
                        if (/android/i.test(navigator.userAgent)) {
                          if (await api.playNativeMedia(t.output_path)) return;
                        }
                        onOpenTaskModal(t);
                      }}
                    >
                      <Play size={14} color="var(--accent)" />
                    </button>
                    <button
                      className="btn btn-icon"
                      title="Déplacer dans Vidéos Privées (AES-256)"
                      onClick={() => onTogglePrivate(t.id)}
                    >
                      <Lock size={14} color="var(--warning)" />
                    </button>
                    <button
                      className="btn btn-icon"
                      title="Supprimer"
                      onClick={() => api.removeDownload(t.id)}
                    >
                      <Trash2 size={14} />
                    </button>
                  </div>
                </div>
              ))
            )}
          </div>
        )}
      </div>

      {/* "Vidéo trouvée" Bottom Action Sheet */}
      {showFoundMenu && probe && (
        <div className="modal-backdrop" onClick={() => setShowFoundMenu(false)}>
          <div
            className="modal"
            style={{ width: 340 }}
            onClick={(e) => e.stopPropagation()}
          >
            <div className="modal-header" style={{ color: "var(--accent)" }}>
              <span>Vidéo trouvée</span>
              <button
                className="btn btn-icon"
                onClick={() => setShowFoundMenu(false)}
              >
                <X size={16} />
              </button>
            </div>
            <button
              className="btn btn-primary"
              style={{ justifyContent: "flex-start" }}
              onClick={quickStartBest}
            >
              <ArrowDown size={15} /> Télécharger
            </button>
            <button
              className="btn"
              style={{ justifyContent: "flex-start" }}
              onClick={() => {
                setShowFoundMenu(false);
                onOpenWorkflowConfirm(probe, probe.url);
              }}
            >
              <Folder size={15} /> Télécharger en tant que...
            </button>
            <button
              className="btn"
              style={{ justifyContent: "flex-start" }}
              onClick={() => {
                setShowFoundMenu(false);
                if (/android/i.test(navigator.userAgent)) {
                  void api.openNativeBrowser(probe.url);
                } else {
                  window.open(probe.url, "_blank");
                }
              }}
            >
              <Play size={15} /> Ouvrir
            </button>
          </div>
        </div>
      )}

      {/* 3-Tab Bottom Navigation Bar */}
      <nav
        style={{
          display: "grid",
          gridTemplateColumns: "repeat(3, 1fr)",
          background: "var(--bg-panel)",
          borderTop: "1px solid var(--border)",
          padding: "6px 0",
        }}
      >
        <button
          className="cat-item"
          style={{
            flexDirection: "column",
            alignItems: "center",
            gap: 3,
            color: tab === "onglet" ? "var(--accent)" : "var(--text-muted)",
          }}
          onClick={() => setTab("onglet")}
        >
          <Layers size={18} />
          <span style={{ fontSize: 11 }}>Onglet</span>
        </button>

        <button
          className="cat-item"
          style={{
            flexDirection: "column",
            alignItems: "center",
            gap: 3,
            position: "relative",
            color: tab === "progression" ? "var(--accent)" : "var(--text-muted)",
          }}
          onClick={() => setTab("progression")}
        >
          <ArrowDown size={18} />
          {activeTasks.length > 0 && (
            <span
              style={{
                position: "absolute",
                top: 2,
                right: "30%",
                background: "#ef4444",
                color: "#fff",
                borderRadius: "999px",
                fontSize: 10,
                padding: "0 5px",
                fontWeight: 700,
              }}
            >
              {activeTasks.length}
            </span>
          )}
          <span style={{ fontSize: 11 }}>Progression</span>
        </button>

        <button
          className="cat-item"
          style={{
            flexDirection: "column",
            alignItems: "center",
            gap: 3,
            color: tab === "termine" ? "var(--accent)" : "var(--text-muted)",
          }}
          onClick={() => setTab("termine")}
        >
          <Folder size={18} />
          <span style={{ fontSize: 11 }}>Terminé</span>
        </button>
      </nav>
    </div>
  );
};
