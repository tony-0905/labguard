"""局域网 / 手机电脑热点一键互传 Laya 训练包与训后模型（纯 Python 标准库，无需外网）。

主机运行后会开启一个简洁网页：
  1. 朋友连上你的热点后，用浏览器打开 http://<你的IP>:8899/ 即可高速下载 laya-gpu-train-kit.zip；
  2. 朋友用 N 卡训完后，在同一个网页上传 output/labguard-laya-trained.zip，文件会自动保存到 laya-service/incoming/。
"""

import argparse
import html
import http.server
import os
import pathlib
import socket
import socketserver
import urllib.parse
import zipfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
KIT_DIR = ROOT / "laya-gpu-train-kit"
KIT_ZIP = ROOT / "laya-gpu-train-kit.zip"
INCOMING_DIR = ROOT / "laya-service" / "incoming"


def ensure_kit_zip():
    if not KIT_DIR.exists():
        raise FileNotFoundError(f"找不到训练包目录：{KIT_DIR}")
    if KIT_ZIP.exists():
        print(f"使用已有压缩包：{KIT_ZIP} ({KIT_ZIP.stat().st_size / 1024 / 1024:.1f} MB)")
        return
    print(f"正在首次打包 {KIT_DIR} -> {KIT_ZIP}（约 845MB，STORE 无损直存仅需数秒）...")
    with zipfile.ZipFile(KIT_ZIP, "w", zipfile.ZIP_STORED) as zf:
        for p in sorted(KIT_DIR.rglob("*")):
            if not p.is_file():
                continue
            rel = p.relative_to(KIT_DIR)
            if rel.parts and rel.parts[0] in (".venv", "output", "__pycache__"):
                continue
            if "__pycache__" in rel.parts:
                continue
            zf.write(p, pathlib.Path("laya-gpu-train-kit") / rel)
    print(f"打包完成：{KIT_ZIP} ({KIT_ZIP.stat().st_size / 1024 / 1024:.1f} MB)")


def list_local_ips():
    ips = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    return ips or ["127.0.0.1"]


class HotspotTransferHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        path = urllib.parse.urlparse(self.path).path
        if path in ("/", "/index.html"):
            self._serve_index()
        elif path == "/download/laya-gpu-train-kit.zip":
            self._serve_zip()
        else:
            self.send_error(404, "Not Found")

    def do_POST(self):
        path = urllib.parse.urlparse(self.path).path
        if path != "/upload":
            self.send_error(404, "Not Found")
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0:
            self.send_error(400, "Empty upload")
            return

        raw_name = urllib.parse.unquote(self.headers.get("X-Filename", "labguard-laya-trained.zip"))
        safe_name = pathlib.Path(raw_name).name or "labguard-laya-trained.zip"
        if not safe_name.endswith(".zip"):
            safe_name += ".zip"
        INCOMING_DIR.mkdir(parents=True, exist_ok=True)
        dest = INCOMING_DIR / safe_name

        remaining = length
        with dest.open("wb") as out:
            while remaining > 0:
                chunk = self.rfile.read(min(1024 * 1024, remaining))
                if not chunk:
                    break
                out.write(chunk)
                remaining -= len(chunk)

        size_mb = dest.stat().st_size / 1024 / 1024
        print(f"[收到模型回传] {dest} ({size_mb:.1f} MB)", flush=True)
        msg = f"上传成功！已保存到主机：{dest.name} ({size_mb:.1f} MB)".encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(msg)))
        self.end_headers()
        self.wfile.write(msg)

    def _serve_index(self):
        size_mb = KIT_ZIP.stat().st_size / 1024 / 1024 if KIT_ZIP.exists() else 0.0
        incoming = sorted(INCOMING_DIR.glob("*.zip")) if INCOMING_DIR.exists() else []
        incoming_html = "".join(
            f"<li>{html.escape(f.name)} ({f.stat().st_size / 1024 / 1024:.1f} MB)</li>"
            for f in incoming
        ) or "<li>暂无已上传文件</li>"

        body = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>LabGuard 热点模型训练包互传</title>
<style>
  body {{ font-family: 'Microsoft YaHei', sans-serif; max-width: 680px; margin: 32px auto; padding: 0 16px; background: #F3F5F8; color: #252B3A; }}
  .card {{ background: #fff; border: 1px solid #DFE1E6; border-radius: 6px; padding: 20px; margin-bottom: 16px; }}
  h1 {{ font-size: 20px; margin-top: 0; color: #191919; }}
  h2 {{ font-size: 15px; margin-top: 0; }}
  .btn {{ display: inline-block; padding: 10px 18px; border-radius: 4px; background: #5E7CE0; color: #fff; text-decoration: none; border: none; cursor: pointer; font-size: 14px; }}
  .btn:hover {{ background: #7693F5; }}
  .muted {{ color: #8A8E99; font-size: 13px; }}
  #status {{ margin-top: 10px; font-weight: 600; color: #24A986; }}
</style>
</head>
<body>
  <div class="card">
    <h1>LabGuard Laya 热点训练包互传</h1>
    <p class="muted">纯局域网/热点高速直传，不走外网流量。</p>
    <h2>步骤 1：下载 GPU 一键训练包</h2>
    <p><a class="btn" href="/download/laya-gpu-train-kit.zip">下载 laya-gpu-train-kit.zip ({size_mb:.1f} MB)</a></p>
    <p class="muted">下载后解压，先双击 <code>01-安装GPU训练依赖.cmd</code>，再双击 <code>02-一键GPU训练并校准评测.cmd</code>（6G显存点 <code>02b</code>）。</p>
  </div>
  <div class="card">
    <h2>步骤 2：训练完成后把模型传回主机</h2>
    <p class="muted">选择训练生成的 <code>output\\labguard-laya-trained.zip</code> 上传：</p>
    <input type="file" id="fileInput" accept=".zip">
    <button class="btn" id="uploadBtn" onclick="uploadFile()">上传回主机</button>
    <div id="status"></div>
    <h3>主机已收到的文件</h3>
    <ul>{incoming_html}</ul>
  </div>
<script>
async function uploadFile() {{
  const input = document.getElementById('fileInput');
  const status = document.getElementById('status');
  if (!input.files.length) {{ status.textContent = '请先选择 output/labguard-laya-trained.zip'; return; }}
  const file = input.files[0];
  status.style.color = '#5E7CE0';
  status.textContent = '正在高速上传 ' + file.name + ' (' + (file.size/1024/1024).toFixed(1) + ' MB)...';
  try {{
    const resp = await fetch('/upload', {{
      method: 'POST',
      headers: {{ 'X-Filename': encodeURIComponent(file.name) }},
      body: file
    }});
    const text = await resp.text();
    status.style.color = resp.ok ? '#24A986' : '#C7000B';
    status.textContent = text;
    if (resp.ok) setTimeout(() => location.reload(), 1200);
  }} catch (e) {{
    status.style.color = '#C7000B';
    status.textContent = '上传失败：' + e.message;
  }}
}}
</script>
</body>
</html>""".encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _serve_zip(self):
        if not KIT_ZIP.exists():
            self.send_error(404, "Zip not ready")
            return
        size = KIT_ZIP.stat().st_size
        self.send_response(200)
        self.send_header("Content-Type", "application/zip")
        self.send_header("Content-Disposition", 'attachment; filename="laya-gpu-train-kit.zip"')
        self.send_header("Content-Length", str(size))
        self.end_headers()
        with KIT_ZIP.open("rb") as f:
            while True:
                chunk = f.read(1024 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)


class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True


def main():
    parser = argparse.ArgumentParser(description="热点局域网互传 Laya GPU 训练包")
    parser.add_argument("--port", type=int, default=8899)
    parser.add_argument("--rebuild-zip", action="store_true")
    args = parser.parse_args()

    if args.rebuild_zip and KIT_ZIP.exists():
        KIT_ZIP.unlink()
    ensure_kit_zip()

    server = ThreadingHTTPServer(("0.0.0.0", args.port), HotspotTransferHandler)
    print("\n========================================================================")
    print("  热点局域网互传服务已启动！让朋友连接你的热点后，用浏览器打开下面任意地址：")
    for ip in list_local_ips():
        print(f"    -> http://{ip}:{args.port}/")
    print("  按 Ctrl+C 停止服务。")
    print("========================================================================\n", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止互传服务。")


if __name__ == "__main__":
    main()
