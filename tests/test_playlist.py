import unittest
from unittest.mock import patch

import android_bridge as bridge


class PlaylistTests(unittest.TestCase):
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
