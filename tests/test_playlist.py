import json
import tempfile
import unittest
from pathlib import Path
from threading import Barrier
from unittest.mock import Mock, patch

import android_bridge as bridge


class PlaylistTests(unittest.TestCase):
    def test_download_all_in_parallel(self):
        ready = Barrier(3, timeout=5)
        listener = Mock()
        listener.isClosed.return_value = False
        saved = {}

        def save(path, name):
            saved[name] = Path(path).read_text()

        def download(url, quality, directory, listener, *, batch):
            file = Path(directory) / "converted.mp3"
            file.write_text(url)
            if int(url.split("/")[-1]) <= 3:
                ready.wait()
            self.assertTrue(batch)
            self.assertEqual(quality, "mp3")
            return {"path": str(file), "name": "Song.mp3"}

        listener.save.side_effect = save
        entries = [{"url": f"/{i}"} for i in range(1, 23)]
        entries[6] = None
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(bridge.yt_dlp, "YoutubeDL") as ydl, \
                patch.object(bridge, "download", side_effect=download):
            ydl.return_value.__enter__.return_value.extract_info.return_value = {"entries": entries}
            payload = dict(action="downloadAll", url="https://example.test/list", quality="mp3")
            result = json.loads(bridge.request(json.dumps(payload), folder, listener))
            self.assertNotIn("playlist_items", ydl.call_args.args[0])
            self.assertEqual(list(Path(folder).iterdir()), [])
        self.assertEqual(result["failed"], [7])
        self.assertEqual(result["total"], 22)
        self.assertEqual(len(saved), 21)
        for i in range(1, 23):
            if i != 7:
                self.assertEqual(saved[f"{i:03} - Song.mp3"], f"https://example.test/{i}")
        self.assertEqual(listener.progress.call_args.args[-1], 100)

    def test_best_video_resolved_per_item(self):
        formats = [dict(vcodec="none", acodec="aac"),
                   dict(vcodec="avc", acodec="none", height=360),
                   dict(vcodec="vp9", acodec="none", height=720)]
        with tempfile.TemporaryDirectory() as folder, patch.object(bridge.yt_dlp, "YoutubeDL") as ydl:
            ydl.return_value.__enter__.return_value.extract_info.return_value = {}
            with self.assertRaisesRegex(ValueError, "did not complete"):
                bridge.download("https://example.test/song", "best", folder, Mock(), batch=True)
            select = ydl.call_args.args[0]["format"]
            self.assertEqual(list(select({"formats": formats})), [formats[2], formats[0]])
            self.assertEqual(list(select({"formats": formats[:2]})), [formats[1], formats[0]])

    def test_pages(self):
        with patch.object(bridge.yt_dlp, "YoutubeDL") as ydl:
            fetch = ydl.return_value.__enter__.return_value.extract_info
            for start, count, more in [(1, 20, True), (21, 20, True), (41, 3, False)]:
                fetch.return_value = {"entries": [{"url": "/clip"}] * count, "playlist_count": 43}
                page = bridge.page("https://example.test/list", start)
                self.assertEqual(page["more"], more)
                self.assertEqual(page["rows"][0]["index"], start)
                self.assertEqual(page["rows"][0]["url"], "https://example.test/clip")
                self.assertEqual(ydl.call_args.args[0]["playlist_items"], f"{start}:{start+19}")

    def test_qualities(self):
        formats = [
            dict(vcodec="none", acodec="none", ext="mhtml"),
            dict(vcodec="none", acodec="aac"),
            dict(vcodec="none", acodec="opus"),
            dict(vcodec="avc", acodec="aac", height=360),
            dict(vcodec="vp9", acodec="none", height=720),
            dict(vcodec="vp9", acodec="none", height=720, fps=60),
        ]
        audio, choices = bridge.streams(formats)
        self.assertEqual(list(choices), ["720p 60fps", "720p", "360p"])
        self.assertEqual(audio["acodec"], "opus")
        self.assertTrue(all(sound is audio for video, sound in choices.values()))
        self.assertIs(bridge.streams(formats[3:])[1]["720p"][1], formats[3])

    def test_no_unsafe_links(self):
        for url in ["file:///etc/passwd", "javascript:alert(1)", "invalid"]:
            with self.assertRaises(ValueError):
                bridge.safe_url(url)
