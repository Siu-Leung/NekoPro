"""Local HTTPS target and a SOCKS5 relay restricted to that target."""
import http.server
import select
import socket
import socketserver
import ssl
import sys
import threading

HOST = b"neko-smoke.test"
SOCKS_PORT = 18080
SOCKS_PORT_B = 18081
HTTPS_PORT = 18443


class HealthHandler(http.server.BaseHTTPRequestHandler):
    latency_probe = threading.Event()

    def do_HEAD(self):
        if self.path == "/download":
            self.send_response(200)
            self.end_headers()
            self.latency_probe.set()
        else:
            self.send_error(404)

    def do_GET(self):
        if self.path == "/check":
            self.send_response(204)
            self.end_headers()
        elif self.path == "/download":
            data = bytes(1024 * 1024)
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data[:65536])
            self.wfile.flush()
            # Keep a real transfer open until the app's concurrent request reaches us.
            self.latency_probe.wait(timeout=4)
            self.wfile.write(data[65536:])
            print("served test download", flush=True)
        elif self.path == "/sub.yaml":
            sub = (
                "proxies:\n"
                f"  - {{ name: API24-Node-A, type: socks5, server: 10.0.2.2, port: {SOCKS_PORT} }}\n"
                f"  - {{ name: API24-Node-B, type: socks5, server: 10.0.2.2, port: {SOCKS_PORT_B} }}\n"
            ).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/yaml; charset=utf-8")
            self.send_header("Content-Length", str(len(sub)))
            self.end_headers()
            self.wfile.write(sub)
            print("served test subscription", flush=True)
        else:
            self.send_error(404)


class SocksHandler(socketserver.StreamRequestHandler):
    # Use a non-buffered reader because the relay takes over the underlying socket.
    rbufsize = 0
    label = "SOCKS"

    def read_exact(self, size):
        chunks = bytearray()
        while len(chunks) < size:
            chunk = self.rfile.read(size - len(chunks))
            if not chunk:
                return bytes(chunks)
            chunks.extend(chunk)
        return bytes(chunks)

    def handle(self):
        self.connection.settimeout(15)
        greeting = self.read_exact(2)
        if len(greeting) != 2 or greeting[0] != 5:
            return
        methods = self.read_exact(greeting[1])
        if len(methods) != greeting[1] or 0 not in methods:
            self.wfile.write(b"\x05\xff")
            return
        self.wfile.write(b"\x05\x00")
        if self.read_exact(4) != b"\x05\x01\x00\x03":
            return
        length = self.read_exact(1)
        if not length:
            return
        raw_host = self.read_exact(length[0])
        if len(raw_host) != length[0]:
            return
        host = raw_host.lower()
        raw_port = self.read_exact(2)
        if len(raw_port) != 2:
            return
        port = int.from_bytes(raw_port, "big")
        if (host, port) != (HOST, HTTPS_PORT):
            self.wfile.write(b"\x05\x02\x00\x01" + bytes(6))
            return
        print(f"{self.label} CONNECT {host.decode()}:{port}", flush=True)
        with socket.create_connection(("127.0.0.1", HTTPS_PORT), timeout=15) as upstream:
            self.wfile.write(b"\x05\x00\x00\x01" + bytes(6))
            peers = {self.connection: upstream, upstream: self.connection}
            while peers:
                readers, _, _ = select.select(list(peers), [], [], 15)
                if not readers:
                    return
                for reader in readers:
                    data = reader.recv(65536)
                    if not data:
                        peers.pop(reader).shutdown(socket.SHUT_WR)
                    else:
                        peers[reader].sendall(data)


class SocksHandlerB(SocksHandler):
    label = "SOCKS-B"


class SocksServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main(cert, key):
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain(cert, key)
    with http.server.ThreadingHTTPServer(("127.0.0.1", HTTPS_PORT), HealthHandler) as https:
        https.socket = tls.wrap_socket(https.socket, server_side=True)
        threading.Thread(target=https.serve_forever, daemon=True).start()
        with SocksServer(("127.0.0.1", SOCKS_PORT_B), SocksHandlerB) as socks_b:
            threading.Thread(target=socks_b.serve_forever, daemon=True).start()
            with SocksServer(("127.0.0.1", SOCKS_PORT), SocksHandler) as socks:
                print("fixture ready", flush=True)
                socks.serve_forever()


if __name__ == "__main__":
    main(*sys.argv[1:])
