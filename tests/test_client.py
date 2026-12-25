"""
End-to-end tests: the client runs against a tracker and peers that are scripted here.

Run with ``python3 tests/test_client.py``. The client is built first unless the
``BITTORRENT_JAR`` environment variable names an existing jar.
"""

import base64
import hashlib
import http.server
import json
import os
import random
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.parse
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BLOCK = 16 * 1024


def bencode(value):
    if isinstance(value, int):
        return b"i%de" % value
    if isinstance(value, str):
        value = value.encode()
    if isinstance(value, bytes):
        return b"%d:%s" % (len(value), value)
    if isinstance(value, list):
        return b"l" + b"".join(map(bencode, value)) + b"e"
    return b"d" + b"".join(bencode(k) + bencode(v) for k, v in sorted(value.items())) + b"e"


class Content:
    """A file and the torrent that describes it."""

    def __init__(self, size=100_000, piece_length=32768):
        self.data = random.Random(size).randbytes(size)
        self.pieces = [self.data[i:i + piece_length] for i in range(0, size, piece_length)]
        self.info = bencode({"length": size, "name": "file", "piece length": piece_length,
                             "pieces": b"".join(hashlib.sha1(p).digest() for p in self.pieces)})
        self.info_hash = hashlib.sha1(self.info).digest()


class Server:
    """Accepts connections on a free port and handles each one in a thread."""

    def __init__(self):
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.port = self.listener.getsockname()[1]
        self.connections = 0
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                connection = self.listener.accept()[0]
            except OSError:
                return
            self.connections += 1
            threading.Thread(target=self.guard, args=(connection,), daemon=True).start()

    def guard(self, connection):
        with connection:
            try:
                self.handle(connection)
            except OSError:
                pass


class Peer(Server):
    """A peer that has all pieces, with options for less convenient behavior."""

    def __init__(self, content, *, pieces=None, extensions=True, extension_first=False, choke_after=None,
                 corrupt=False, delay=0.0, info_hash=None, wrong_metadata=False, stop_after=None):
        self.content = content
        self.available = range(len(content.pieces)) if pieces is None else pieces
        self.extensions = extensions
        self.extension_first = extension_first
        self.choke_after = choke_after
        self.stop_after = stop_after
        self.corrupt = corrupt
        self.delay = delay
        self.info_hash = info_hash or content.info_hash
        self.info = content.info[::-1] if wrong_metadata else content.info
        self.served = 0
        super().__init__()

    def handle(self, connection):
        connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        stream = connection.makefile("rb")

        def send(kind, payload=b""):
            connection.sendall(struct.pack(">IB", len(payload) + 1, kind) + payload)

        stream.read(68)
        reserved = b"\0\0\0\0\0\x10\0\0" if self.extensions else bytes(8)
        connection.sendall(b"\x13BitTorrent protocol" + reserved + self.info_hash + b"-XX0001-abcdefghijkl")
        bits = bytearray((len(self.content.pieces) + 7) // 8)
        for piece in self.available:
            bits[piece // 8] |= 0x80 >> piece % 8
        extended = b"\0" + bencode({"m": {"ut_metadata": 7}, "metadata_size": len(self.info)})
        if self.extension_first:
            send(20, extended)
        send(5, bytes(bits))
        connection.sendall(bytes(4))  # A keep-alive.

        while header := stream.read(4):
            message = stream.read(int.from_bytes(header, "big"))
            if message[0] == 20 and message[1] == 0 and not self.extension_first:
                send(20, extended)
            elif message[0] == 20 and message[1] == 7:
                block = int(message.split(b"piecei")[1].split(b"e")[0])
                send(20, b"\x01" + bencode({"msg_type": 1, "piece": block, "total_size": len(self.info)})
                     + self.info[block * BLOCK:(block + 1) * BLOCK])
            elif message[0] == 2:
                send(1)
            elif message[0] == 6:
                threading.Timer(self.delay, self.serve, (send, *struct.unpack(">III", message[1:]))).start() \
                    if self.delay else self.serve(send, *struct.unpack(">III", message[1:]))
                if self.served == self.stop_after:
                    return
                if self.served == self.choke_after:
                    self.choke(connection, stream, send)

    def serve(self, send, piece, begin, length):
        data = self.content.pieces[piece][begin:begin + length]
        self.served += 1
        try:
            send(7, struct.pack(">II", piece, begin) + (bytes(length) if self.corrupt else data))
        except OSError:
            pass

    def choke(self, connection, stream, send):
        """Drops all requests that are open, as peers do when they choke."""
        send(0)
        connection.settimeout(0.3)
        try:
            while True:
                connection.recv(65536)
        except TimeoutError:
            connection.settimeout(None)
        self.choke_after = None
        send(1)


class Tracker:
    def __init__(self, reply):
        self.queries = []
        tracker = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                tracker.queries.append(self.path)
                self.send_response(200)
                self.end_headers()
                self.wfile.write(bencode(reply))

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_port}/announce"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()


def compact(*ports):
    return b"".join(bytes([127, 0, 0, 1]) + struct.pack(">H", port) for port in ports)


class ClientTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.jar = os.environ.get("BITTORRENT_JAR")
        if not cls.jar:
            subprocess.run(["mvn", "-q", "-B", "package", f"-Ddir={temporary.name}"], cwd=ROOT, check=True)
            cls.jar = f"{temporary.name}/codecrafters-bittorrent.jar"
        java = Path(os.environ["JAVA_HOME"], "bin", "java") if "JAVA_HOME" in os.environ else "java"
        cls.command = [str(java), "--enable-preview", "-jar", os.path.abspath(cls.jar)]

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.output = self.directory / "output"

    def run_client(self, *args):
        return subprocess.run([*self.command, *map(str, args)], capture_output=True, text=True, timeout=10)

    def succeed(self, *args):
        result = self.run_client(*args)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout

    def fail_with(self, message, *args):
        result = self.run_client(*args)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(message, result.stderr)
        self.assertNotIn("Exception in thread", result.stderr)

    def track(self, *peers):
        ports = [peer if isinstance(peer, int) else peer.port for peer in peers]
        return Tracker({"interval": 60, "peers": compact(*ports)})

    def torrent(self, content, tracker, **extra):
        path = self.directory / "file.torrent"
        path.write_bytes(b"d8:announce" + bencode(tracker if isinstance(tracker, str) else tracker.url)
                         + b"".join(bencode(k) + bencode(v) for k, v in extra.items())
                         + b"4:info" + content.info + b"e")
        return path

    def magnet(self, content, tracker):
        return f"magnet:?xt=urn:btih:{content.info_hash.hex()}&dn=file&tr={urllib.parse.quote(tracker.url, safe='')}"

    def closed_port(self):
        with socket.create_server(("127.0.0.1", 0)) as s:
            return s.getsockname()[1]

    # ── Bencode ──────────────────────────────────────────────────────────────

    def test_decode(self):
        for text, expected in (("5:hello", "hello"), ("i-52e", -52), ("i4294967300e", 4294967300), ("le", []),
                               ("lli4eei5ee", [[4], 5]), ("d3:foo3:bar5:helloi52ee", {"foo": "bar", "hello": 52})):
            self.assertEqual(json.loads(self.succeed("decode", text)), expected)

    def test_decode_prints_text_unchanged(self):
        self.assertEqual(self.succeed("decode", "7:a<b>&'c").strip(), "\"a<b>&'c\"")

    def test_decode_reports_errors(self):
        for text in ("5:abc", "i12", "ie", "l", "x", "i1ei2e", "di1ei2ee", "99999999999:a", "l" * 5000):
            self.fail_with("Invalid bencoded data", "decode", text)

    # ── Torrent files and magnet links ───────────────────────────────────────

    def test_info(self):
        content = Content()
        lines = self.succeed("info", self.torrent(content, "http://tracker/announce")).splitlines()
        self.assertEqual(lines[:5], ["Tracker URL: http://tracker/announce", "Length: 100000",
                                     f"Info Hash: {content.info_hash.hex()}", "Piece Length: 32768", "Piece Hashes:"])
        self.assertEqual(lines[5:], [hashlib.sha1(p).hexdigest() for p in content.pieces])

    def test_invalid_input_is_reported(self):
        multiple = self.directory / "multiple.torrent"
        multiple.write_bytes(bencode({"announce": "http://t", "info": {"files": [], "name": "x"}}))
        self.fail_with("several files", "info", multiple)
        self.fail_with("not found", "info", self.directory / "missing")
        self.fail_with("Usage", )
        self.fail_with("Usage", "nonsense")
        self.fail_with("Usage", "info")

    def test_magnet_parse(self):
        info_hash = bytes(range(100, 120))
        for text in (info_hash.hex(), info_hash.hex().upper(), base64.b32encode(info_hash).decode()):
            output = self.succeed("magnet_parse", f"magnet:?xt=urn:btih:{text}&tr=http%3A%2F%2Ft%2Fannounce")
            self.assertEqual(output.splitlines(), ["Tracker URL: http://t/announce", f"Info Hash: {info_hash.hex()}"])

    # ── Trackers ─────────────────────────────────────────────────────────────

    def test_peers(self):
        tracker = self.track(1000, 2000)
        content = Content()
        self.assertEqual(self.succeed("peers", self.torrent(content, tracker)), "127.0.0.1:1000\n127.0.0.1:2000\n")
        self.assertIn(content.info_hash, urllib.parse.unquote_to_bytes(tracker.queries[0]))

    def test_peers_as_a_list_of_dictionaries(self):
        tracker = Tracker({"peers": [{"ip": "127.0.0.1", "port": 1000}]})
        self.assertEqual(self.succeed("peers", self.torrent(Content(), tracker)), "127.0.0.1:1000\n")

    def test_tracker_url_with_a_query(self):
        tracker = self.track(1000)
        self.succeed("peers", self.torrent(Content(), tracker.url + "?key=1"))
        self.assertIn("?key=1&info_hash=", tracker.queries[0])

    def test_tracker_failure_is_reported(self):
        tracker = Tracker({"failure reason": "torrent not registered"})
        self.fail_with("torrent not registered", "peers", self.torrent(Content(), tracker))

    def test_next_tracker_is_used(self):
        path = self.torrent(Content(), f"http://127.0.0.1:{self.closed_port()}/",
                            **{"announce-list": [[self.track(1000).url]]})
        self.assertEqual(self.succeed("peers", path), "127.0.0.1:1000\n")

    # ── Downloads ────────────────────────────────────────────────────────────

    def test_handshake(self):
        content = Content()
        peer = Peer(content)
        path = self.torrent(content, "http://unused")
        self.assertEqual(self.succeed("handshake", path, f"127.0.0.1:{peer.port}").strip(),
                         "Peer ID: " + b"-XX0001-abcdefghijkl".hex())

    def test_peer_with_another_torrent_is_rejected(self):
        content = Content()
        peer = Peer(content, info_hash=bytes(20))
        self.fail_with("different torrent", "handshake", self.torrent(content, "http://x"), f"127.0.0.1:{peer.port}")

    def check_download(self, content, *peers):
        self.succeed("download", "-o", self.output, self.torrent(content, self.track(*peers)))
        self.assertEqual(self.output.read_bytes(), content.data)

    def test_download_piece(self):
        content = Content()
        path = self.torrent(content, self.track(Peer(content)))
        for piece in (0, len(content.pieces) - 1):
            self.succeed("download_piece", "-o", self.output, path, piece)
            self.assertEqual(self.output.read_bytes(), content.pieces[piece])
        self.fail_with("4 pieces", "download_piece", "-o", self.output, path, 4)

    def test_download(self):
        content = Content(3_000_000)
        self.check_download(content, Peer(content))

    def test_unreachable_peers_are_skipped(self):
        content = Content()
        self.check_download(content, self.closed_port(), Peer(content))

    def test_wrong_data_is_replaced_by_another_peer(self):
        content = Content()
        self.check_download(content, Peer(content, corrupt=True), Peer(content))

    def test_pieces_from_a_lost_peer_are_downloaded_again(self):
        content = Content(1_000_000)
        self.check_download(content, Peer(content, stop_after=5), Peer(content, delay=0.02))

    def test_pieces_are_combined_from_several_peers(self):
        content = Content(1_000_000)
        count = len(content.pieces)
        self.check_download(content, Peer(content, pieces=range(0, count, 2)), Peer(content, pieces=range(1, count, 2)))

    def test_requests_are_repeated_after_a_choke(self):
        content = Content(500_000)
        self.check_download(content, Peer(content, choke_after=5))

    def test_requests_are_pipelined(self):
        content = Content(2_000_000, piece_length=BLOCK)
        start = time.time()
        self.check_download(content, Peer(content, delay=0.05))
        self.assertLess(time.time() - start, 3)  # One request at a time takes over 6 seconds.

    def test_failed_download_leaves_the_existing_file(self):
        content = Content()
        self.output.write_text("old")
        path = self.torrent(content, self.track(Peer(content, pieces=[0])))
        self.fail_with("Download failed", "download", "-o", self.output, path)
        self.assertEqual(self.output.read_text(), "old")
        self.assertEqual({p.name for p in self.directory.iterdir()}, {"output", "file.torrent"})

    # ── Magnet links ─────────────────────────────────────────────────────────

    def test_magnet_handshake(self):
        content = Content()
        for peer, extra in ((Peer(content), ["Peer Metadata Extension ID: 7"]), (Peer(content, extensions=False), [])):
            self.assertEqual(self.succeed("magnet_handshake", self.magnet(content, self.track(peer))).splitlines(),
                             ["Peer ID: " + b"-XX0001-abcdefghijkl".hex(), *extra])

    def test_magnet_info_when_the_extension_handshake_comes_first(self):
        content = Content()
        output = self.succeed("magnet_info", self.magnet(content, self.track(Peer(content, extension_first=True))))
        self.assertIn("Length: 100000\n", output)
        self.assertIn(hashlib.sha1(content.pieces[-1]).hexdigest(), output)

    def test_magnet_download(self):
        content = Content(300_000)
        peer = Peer(content)
        link = self.magnet(content, self.track(peer))
        self.assertIn(link, self.succeed("magnet_download", "-o", self.output, link))
        self.assertEqual(self.output.read_bytes(), content.data)
        self.assertEqual(peer.connections, 1)
        self.succeed("magnet_download_piece", "-o", self.output, link, 9)
        self.assertEqual(self.output.read_bytes(), content.pieces[9])

    def test_metadata_larger_than_one_block(self):
        content = Content(1_500_000, piece_length=1024)
        self.assertGreater(len(content.info), BLOCK)
        self.succeed("magnet_download", "-o", self.output, self.magnet(content, self.track(Peer(content))))
        self.assertEqual(self.output.read_bytes(), content.data)

    def test_wrong_metadata_is_rejected(self):
        content = Content()
        bad = Peer(content, wrong_metadata=True)
        self.fail_with("wrong metadata", "magnet_info", self.magnet(content, self.track(bad)))
        self.assertIn("Length: 100000", self.succeed("magnet_info", self.magnet(content, self.track(bad, Peer(content)))))


if __name__ == "__main__":
    unittest.main()
