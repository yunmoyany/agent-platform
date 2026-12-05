# -*- coding: utf-8 -*-
"""
本地 embedding 微服务(阶段 4)

为什么要把 embedding 单独做成一个微服务?(面试高频点)
  1. 智谱/百炼/Kimi 的 embedding API 实测全部不可用(见开发记录),
     只有本地 fastembed + bge-small-zh-v1.5 可用 → 必须本地算向量
  2. 本地算向量是 Python 生态最成熟(fastembed/ONNX),Java 侧用 HTTP 调用,
     各用所长,也方便以后单独部署/升级模型
  3. 微服务化 = 工程化:不用改 Java 代码就能换模型、扩机器

接口:
  GET  /health          -> {"status":"ok","model":"BAAI/bge-small-zh-v1.5"}
  POST /embed           -> 请求 {"texts":["句子1","句子2"]}
                          响应 {"vectors":[[0.1,...],[0.2,...]],"dim":512}

只监听 127.0.0.1(本机调用),无 CORS 需求;纯标准库,零额外依赖。
启动:run-embed.bat 或 python server.py
"""
import json
import os
# 只用 Python 标准库自带的 HTTP 服务器:一个两接口的小服务不值得引入 Flask/FastAPI 依赖
# ThreadingHTTPServer:每来一个请求开一个线程处理,避免阻塞后续请求
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

# 本地中文 embedding 模型(bge-small-zh-v1.5,512 维,fastembed 内置 ONNX 推理)
MODEL_NAME = "BAAI/bge-small-zh-v1.5"
# 服务端口:只监听本机 127.0.0.1,与前端 5175、Java 后端 8083 错开
PORT = 8601
# 预留的请求日志文件路径常量(当前代码未写入该文件,requests.log 非本脚本生成)
LOG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "requests.log")

# 模块级模型单例:整个进程只加载一次,避免每次请求都重新载入 ~100MB 模型
_model = None


def get_model():
    """懒加载:首次请求才加载模型(约 100MB,已缓存则秒开)"""
    global _model
    if _model is None:
        # 延迟 import:只有真正要用模型时才加载 fastembed(启动更快,也便于体检依赖)
        from fastembed import TextEmbedding
        _model = TextEmbedding(MODEL_NAME)
    return _model


class Handler(BaseHTTPRequestHandler):
    # 静默访问日志,避免刷屏
    def log_message(self, fmt, *args):
        pass

    # 统一的 JSON 响应出口:UTF-8 编码 + 显式 Content-Length,保证中文不乱码
    def _send_json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    # GET 路由:/health 供 Java 后端探活,其余一律 404
    def do_GET(self):
        if self.path == "/health":
            self._send_json({"status": "ok", "model": MODEL_NAME})
        else:
            self._send_json({"error": "not found"}, 404)

    def _read_body(self):
        """兼容 Content-Length 与 chunked 两种编码(Java RestClient 发 chunked)"""
        length = self.headers.get("Content-Length")
        if length is not None:
            # 分支 1:普通请求体,按 Content-Length 循环读满
            n = int(length)
            data = b""
            while len(data) < n:
                part = self.rfile.read(n - len(data))
                if not part:
                    break
                data += part
            return data
        # 分支 2:分块传输(chunked),手工解析:每块先是 16 进制的长度行,再读数据 + CRLF
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            data = b""
            while True:
                line = self.rfile.readline().strip()
                if not line:
                    break
                size = int(line.split(b";")[0], 16)
                if size == 0:
                    self.rfile.readline()  # 结束块后的 CRLF
                    break
                data += self.rfile.read(size)
                self.rfile.readline()  # chunk 数据后的 CRLF
            return data
        # 既没有 Content-Length 也不是 chunked:按空请求体处理
        return b""

    # POST 路由:唯一的业务接口 /embed(批量文本 → 向量)
    def do_POST(self):
        if self.path != "/embed":
            self._send_json({"error": "not found"}, 404)
            return
        try:
            data = self._read_body()
            req = json.loads(data)
            texts = req.get("texts", [])
            # 参数校验:texts 必须为非空数组
            if not isinstance(texts, list) or not texts:
                self._send_json({"error": "texts 不能为空"}, 400)
                return
            # embed 返回生成器,元素是 numpy 数组:逐个转 list 再序列化
            vectors = [v.tolist() for v in get_model().embed(texts)]
            # dim 一并返回,方便 Java 端校验维度/建表
            dim = len(vectors[0]) if vectors else 0
            self._send_json({"vectors": vectors, "dim": dim})
        except Exception as e:  # 模型加载失败/输入非法都返回 500 + 原因
            self._send_json({"error": str(e)}, 500)


# 直接运行入口:python server.py(或 run-embed.bat),前台阻塞常驻
if __name__ == "__main__":
    print(f"embedding 服务启动: http://127.0.0.1:{PORT}  model={MODEL_NAME}")
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()