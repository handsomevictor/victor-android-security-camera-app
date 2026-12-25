# tsa_server.py：本地时间戳服务器，只用来测试。模拟器里访问 http://10.0.2.2:端口/ok
# 路径决定行为：/ok 正常，/silent 不应答，/garbage 乱回，/500 报错
import atexit, http.server, os, shutil, subprocess, sys, tempfile, threading, time
def start(port=0, host="127.0.0.1"):
    d = tempfile.mkdtemp(); atexit.register(shutil.rmtree, d, True); f = lambda n: os.path.join(d, n);   # 里面是现造的假钥匙，退出时删掉
    run = lambda *a: subprocess.run(["openssl", *a], check=True, capture_output=True)
    open(f("serial"), "w").write("01\n")
    open(f("ext"), "w").write("basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=critical,timeStamping\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n")
    open(f("cnf"), "w").write(f"""[tsa]
default_tsa=t
[t]
serial={f("serial")}
signer_cert={f("tsa.pem")}
certs={f("ca.pem")}
signer_key={f("tsa.key")}
signer_digest=sha256
default_policy=1.2.3.4.1
digests=sha256,sha384,sha512
accuracy=secs:1
ess_cert_id_alg=sha256
""")
    run("ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", f("ca.key"))
    run("req", "-x509", "-new", "-key", f("ca.key"), "-sha256", "-days", "3650", "-subj", "/CN=Test TSA Root", "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign", "-out", f("ca.pem"))
    run("req", "-new", "-newkey", "rsa:2048", "-nodes", "-keyout", f("tsa.key"), "-subj", "/CN=Test TSA", "-out", f("csr"))
    run("x509", "-req", "-in", f("csr"), "-CA", f("ca.pem"), "-CAkey", f("ca.key"), "-CAcreateserial", "-days", "3650", "-sha256", "-extfile", f("ext"), "-out", f("tsa.pem"))
    class H(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            q = self.rfile.read(int(self.headers["Content-Length"])); mode = self.path.strip("/"); H.log.append((mode, q))
            if mode == "silent": time.sleep(60); return
            body = b"not a timestamp"
            if mode == "ok":
                p = f(f"q{len(H.log)}"); open(p, "wb").write(q); body = subprocess.run(["openssl", "ts", "-reply", "-config", f("cnf"), "-queryfile", p], capture_output=True).stdout
            self.send_response(500 if mode == "500" else 200); self.send_header("Content-Type", "application/timestamp-reply"); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
        def log_message(self, *a): pass
    H.log = []; start.log = H.log                       # 收到的每个请求都留着，测试时核对里面只有哈希
    s = http.server.ThreadingHTTPServer((host, port), H); s.daemon_threads = True; threading.Thread(target=s.serve_forever, daemon=True).start()
    return f"http://127.0.0.1:{s.server_port}/", open(f("ca.pem")).read()
if __name__ == "__main__":
    url, ca = start(int(sys.argv[1]) if len(sys.argv) > 1 else 8318, "0.0.0.0"); print(url + "ok"); print(ca); threading.Event().wait()
