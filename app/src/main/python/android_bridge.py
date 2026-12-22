import traceback
from pathlib import Path

from vfetch.download import extract as _extract, build_options, final_path
from vfetch.formats import group_formats
import yt_dlp


def _simplify_formats(info):
    groups = group_formats(info)
    out = []
    for name in ("VIDEO + AUDIO", "VIDEO ONLY", "AUDIO ONLY"):
        for item in groups.get(name, []):
            out.append({
                "group": name,
                "format_id": str(item.get("format_id", "")),
                "ext": item.get("ext") or "",
                "height": int(item.get("height") or 0),
                "fps": float(item.get("fps") or 0),
                "vcodec": item.get("vcodec") or "",
                "acodec": item.get("acodec") or "",
                "abr": float(item.get("abr") or item.get("tbr") or 0),
                "tbr": float(item.get("tbr") or 0),
                "note": item.get("format_note") or "",
                "filesize": int(item.get("filesize") or item.get("filesize_approx") or 0),
            })
    return out


def fetch_info(url):
    try:
        info = _extract(url)
        return {
            "ok": True,
            "title": info.get("title") or "Untitled",
            "uploader": info.get("uploader") or info.get("channel") or "",
            "duration": int(info.get("duration") or 0),
            "thumbnail": info.get("thumbnail") or "",
            "webpage_url": info.get("webpage_url") or url,
            "formats": _simplify_formats(info),
        }
    except Exception as e:
        return {"ok": False, "error": str(e), "trace": traceback.format_exc()}


class _HookLogger:
    def debug(self, msg): pass
    def warning(self, msg): pass
    def error(self, msg): pass


def download_video(url, format_id, out_dir, ffmpeg_location=None, progress_listener=None):
    """
    Downloads using yt-dlp into out_dir (a local filesystem path).
    progress_listener may be a Java object with onProgress(percent,status,speed,eta).
    Returns dict with ok/path/error.
    """
    try:
        out = Path(out_dir)
        out.mkdir(parents=True, exist_ok=True)

        def emit(pct, status, speed, eta):
            if not progress_listener:
                return
            try:
                progress_listener.onProgress(float(pct), str(status), float(speed), float(eta))
            except Exception:
                pass

        def hook(d):
            status = d.get("status", "")
            if status == "downloading":
                total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
                downloaded = d.get("downloaded_bytes") or 0
                pct = (downloaded * 100.0 / total) if total else -1.0
                speed = d.get("speed") or 0
                eta = d.get("eta") or 0
                emit(pct, "downloading", speed, eta)
            elif status == "finished":
                emit(100.0, "processing", 0.0, 0.0)

        profile = format_id or "best"
        # On Android we usually don't have ffmpeg; avoid merge-dependent profiles.
        has_ffmpeg = bool(ffmpeg_location)
        if not has_ffmpeg and profile in ("best", "bv*+ba/b", "bv+ba/b"):
            profile = "b"  # best single-file (no merge)
        options = build_options(out, profile, ffmpeg=has_ffmpeg)
        options["progress_hooks"] = [hook]
        options["logger"] = _HookLogger()
        options["noplaylist"] = True
        options.setdefault("retries", 10)
        options.setdefault("fragment_retries", 10)
        options.setdefault("quiet", True)
        options.setdefault("no_warnings", True)
        if ffmpeg_location:
            options["ffmpeg_location"] = ffmpeg_location

        with yt_dlp.YoutubeDL(options) as ydl:
            info = ydl.extract_info(url, download=True)

        path = final_path(info)
        if not path:
            files = [p for p in out.iterdir() if p.is_file()]
            path = max(files, key=lambda p: p.stat().st_mtime) if files else None

        if not path or not path.exists():
            return {"ok": False, "error": "Download finished but output file was not found."}

        return {"ok": True, "path": str(path), "name": path.name, "size": path.stat().st_size}
    except Exception as e:
        return {"ok": False, "error": str(e), "trace": traceback.format_exc()}
