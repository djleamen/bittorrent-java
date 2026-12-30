[![progress-banner](https://backend.codecrafters.io/progress/bittorrent/7d2df294-f15e-4aa9-b05a-23e9277cd90e)](https://app.codecrafters.io/users/codecrafters-bot?r=2qF)

# bittorrent-java

A command-line BitTorrent client written in Java. It downloads single-file torrents from
`.torrent` files and magnet links. Built for the CodeCrafters
["Build Your Own BitTorrent"](https://app.codecrafters.io/courses/bittorrent/overview) challenge.

![Torrent details, a 40 MB download from a libtorrent peer, and a magnet link](docs/demo.png)

## Run it

You need Java 25 and [Maven](https://maven.apache.org).

```sh
./your_program.sh download -o sample.txt sample.torrent
```

| Command | What it does |
| --- | --- |
| `decode <value>` | Prints a bencoded value as JSON |
| `info <torrent>` | Shows the tracker, length, info hash and piece hashes |
| `peers <torrent>` | Lists the peers that the tracker knows |
| `handshake <torrent> <host:port>` | Prints the ID of a peer |
| `download_piece -o <output> <torrent> <index>` | Downloads one piece |
| `download -o <output> <torrent>` | Downloads the file |
| `magnet_parse <link>` | Shows the trackers and info hash of a magnet link |
| `magnet_handshake <link>` | Prints the ID of a peer and of its metadata extension |
| `magnet_info <link>` | Gets the torrent's details from a peer |
| `magnet_download_piece -o <output> <link> <index>` | Downloads one piece |
| `magnet_download -o <output> <link>` | Downloads the file |

## How it works

| File | Role |
| --- | --- |
| `BencodeDecoder` | Decodes bencoded data |
| `Torrent`, `MagnetLink` | Read torrent files and magnet links |
| `TrackerClient` | Asks HTTP trackers for peers |
| `PeerConnection` | Speaks the peer protocol, including metadata exchange for magnet links |
| `Downloader` | Shares the pieces out among up to 30 peers |

- Each peer has 10 requests open at a time, so the connection does not sit idle between blocks.
- Each piece is checked against its SHA-1 hash. If a peer fails or sends wrong data, other peers
  take over its pieces.
- The output file appears only when the download is complete.

UDP trackers, torrents with several files, DHT and uploading are not supported.

## Tests

The tests are written in Python with no dependencies. They build the client and run it against
a scripted tracker and peers:

```sh
python3 tests/test_client.py
```
