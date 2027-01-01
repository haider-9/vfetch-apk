"""Small JSON API between the bundled UI, yt-dlp and Android media codecs."""
import json
import re
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import urljoin, urlsplit

import yt_dlp
from vfetch.download import QuietLogger, first_entry

PAGE = 20


def options(**extra):
    return dict(quiet=True, no_warnings=True, logger=QuietLogger(), **extra)


def safe_url(value):
    parsed = urlsplit(value)
    if parsed.scheme not in ("https", "http") or not parsed.hostname:
        raise ValueError("Paste an HTTP or HTTPS link.")
    return value


def summary(item, base, index):
    item = item or {}
    url = item.get("webpage_url") or item.get("url")
    if url:
        url = urljoin(base, url)
    thumbs = item.get("thumbnails") or []
    image = item.get("thumbnail") or next((t.get("url") for t in reversed(thumbs) if t.get("url")), "")
    return dict(index=index, title=item.get("title") or item.get("id") or "Unavailable",
                by=item.get("uploader") or item.get("channel") or "",
                duration=int(item.get("duration") or 0), image=image,
                url=url if url and url.startswith(("https://", "http://")) else "")


def page(url, start=None):
    if start is not None and start < 1:
        raise ValueError("Invalid playlist position.")
    opts = options(noplaylist=False, extract_flat="in_playlist", skip_download=True)
    if start is not None:
        opts["playlist_items"] = f"{start}:{start + PAGE - 1}"
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=False)
    if not info or "entries" not in info:
        raise ValueError("No playlist found. Try the Video tab.")
    rows = [summary(e, url, n) for n, e in enumerate(info.get("entries") or [], start or 1)]
    count = info.get("playlist_count")
    if not rows and start in (None, 1):
        raise ValueError("This playlist has no items.")
    return dict(title=info.get("title") or "Playlist", rows=rows,
                more=start is not None and len(rows) == PAGE and
                (count is None or start + len(rows) <= int(count)))


def label(f):
    h = f.get("height")
    if not h:
        return str(f.get("format_note") or f.get("resolution") or f["format_id"])
    result = f"{h}p"
    if (f.get("fps") or 0) > 30:
        result += f' {f["fps"]:g}fps'
    if f.get("dynamic_range") not in (None, "SDR"):
        result += " " + f["dynamic_range"]
    return result


def streams(formats):
    # Formats arrive sorted in ascending order of yt-dlp preference.
    good = [f for f in reversed(formats) if not f.get("has_drm")
            and f.get("ext") not in ("mhtml", "mjpeg")
            and "storyboard" not in str(f.get("format_note")).lower()]
    audio = next((f for f in good if f.get("vcodec") == "none" and f.get("acodec") != "none"), None)
    embedded = next((f for f in good if f.get("acodec") not in (None, "none")
                     and f.get("vcodec") != "none"), None)
    video = {}
    for f in good:
        if f.get("vcodec") == "none":
            continue
        track = audio or (embedded if f.get("acodec") == "none" else f)
        if track:
            video.setdefault(label(f), (f, track))
    return audio or embedded, dict(sorted(video.items(), key=lambda p: (
        p[1][0].get("height") or 0, p[1][0].get("fps") or 0), reverse=True))


def details(url):
    with yt_dlp.YoutubeDL(options(noplaylist=True, playlist_items="1", skip_download=True)) as ydl:
        info = first_entry(ydl.extract_info(url, download=False))
    if not info:
        raise ValueError("No playable media found.")
    audio, video = streams(info.get("formats", []))
    row = summary(info, url, 0)
    row.update(url=url, qualities=list(video), audio=bool(audio))
    return row


def download(url, choice, directory, listener, *, batch=False):
    last = 0
    def progress(d):
        nonlocal last
        if batch:
            if listener.isClosed():
                raise yt_dlp.utils.DownloadCancelled()
            return
        now = time.monotonic()
        if d.get("status") != "downloading" or now - last < .25:
            return
        last = now
        total = d.get("total_bytes") or d.get("total_bytes_estimate")
        pct = min(100, int(d.get("downloaded_bytes", 0)*100/total)) if total else -1
        listener.progress("Downloading audio" if d["info_dict"].get("vcodec") == "none"
                          else "Downloading video", pct)

    def select(ctx):
        audio, video = streams(ctx["formats"])
        if choice == "mp3":
            if not audio:
                raise ValueError("No audio track available.")
            yield audio
        else:
            quality = next(iter(video), None) if choice == "best" else choice
            if quality not in video:
                raise ValueError("That quality is unavailable. Please reload the item.")
            picture, sound = video[quality]
            yield picture
            if sound is not picture:
                yield sound

    folder = Path(directory)
    opts = options(noplaylist=True, playlist_items="1", format=select, fixup="never",
                   outtmpl=str(folder / "%(autonumber)s-%(format_id)s.%(ext)s"),
                   progress_hooks=[progress], concurrent_fragment_downloads=3)
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = first_entry(ydl.extract_info(url, download=True))
    files = [Path(d["filepath"]) for d in info.get("requested_downloads", []) if d.get("filepath")]
    if not files or any(not f.is_file() for f in files):
        raise ValueError("The download did not complete.")
    result = files[0]
    if choice == "mp3" and result.suffix.lower() != ".mp3":
        if not batch:
            listener.progress("Converting to MP3", -1)
        result = folder / "converted.mp3"
        listener.encode(str(files[0]), str(result))
    elif len(files) == 2:
        if not batch:
            listener.progress("Merging video and audio", -1)
        result = folder / "merged.mkv"
        listener.merge(str(files[0]), str(files[1]), str(result))
    if not result.is_file() or not result.stat().st_size:
        raise ValueError("Could not finish the media file.")
    title = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", info.get("title") or "VFetch")
    title = title.encode()[:165].decode(errors="ignore").strip(" .") or "VFetch"
    suffix = "" if choice == "mp3" else " - " + re.sub(r"[^a-zA-Z0-9 .-]", "", choice)[:32]
    return dict(path=str(result), name=title + suffix + result.suffix)


def download_all(url, choice, directory, listener):
    if choice not in ("mp3", "best"):
        raise ValueError("Choose MP3 or best video.")
    listener.progress("Loading entire playlist", -1)
    rows = page(url)["rows"]
    total = len(rows)

    def save(row):
        if listener.isClosed():
            return
        if not row["url"]:
            raise ValueError("Item unavailable.")
        with TemporaryDirectory(dir=directory) as work:
            result = download(safe_url(row["url"]), choice, work, listener, batch=True)
            listener.save(result["path"], f'{row["index"]:03} - {result["name"]}')

    failed = []
    first_error = ""
    listener.progress(f"Playlist · 0 of {total}", 0)
    with ThreadPoolExecutor(max_workers=3) as pool:
        jobs = {pool.submit(save, row): row["index"] for row in rows}
        for done, job in enumerate(as_completed(jobs), 1):
            if listener.isClosed():
                break
            try:
                job.result()
            except Exception as error:
                failed.append(jobs[job])
                if not first_error:
                    first_error = f"#{jobs[job]} {str(error)[:180]}"
            listener.progress(f"Playlist · {done} of {total} · {len(failed)} failed",
                              done * 100 // total)
    return dict(total=total, failed=sorted(failed), error=first_error)


def request(payload, directory, listener):
    args = json.loads(payload)
    url = safe_url(args["url"].strip())
    if args["action"] == "list":
        data = page(url, int(args["start"]))
    elif args["action"] == "info":
        data = details(url)
    elif args["action"] == "download":
        data = download(url, args["quality"], directory, listener)
    elif args["action"] == "downloadAll":
        data = download_all(url, args["quality"], directory, listener)
    else:
        raise ValueError("Unknown request")
    return json.dumps(data)
