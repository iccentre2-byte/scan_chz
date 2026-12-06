import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "companion_pc"))
from server import Handler, Server, State
from transport import setup


def main():
    work = Path(sys.argv[1])
    bind_ip = sys.argv[2]
    work.mkdir()
    settings = setup(work)
    with Server((bind_ip, 0), Handler) as server:
        settings["lanPort"] = server.server_port
        server.state = State(work, settings, bind_ip)
        server.lane = "lan"
        server.tls_context = settings["sslContext"]
        qr = server.state.connection(bind_ip)["pairing"]
        pair_file = work / "pairing"
        temporary = pair_file.with_suffix(".tmp")
        temporary.write_text(qr, encoding="utf-8")
        temporary.replace(pair_file)
        server.serve_forever()


if __name__ == "__main__":
    main()
