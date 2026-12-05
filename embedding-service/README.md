# embedding-service · 本地向量服务

`fastembed` + `BAAI/bge-small-zh-v1.5`(ONNX,512 维)的本地 embedding 微服务,
给 agent-platform 后端提供向量计算接口。

> 为什么单独一个 Python 微服务,而不是 Java 直接算?
> 智谱/百炼/Kimi 的 embedding API 实测均不可用(见项目《开发记录》),
> 本地算向量又是 Python 生态最成熟;微服务化后 Java 后端只发 HTTP,
> 换模型/升级/扩容都不动 Java 代码 —— 也是面试可讲的架构决策。

## 启动

```bat
run-embed.bat        # 一键:建 venv(首次)→ 装依赖 → 启动
```

或手动:

```bash
python -m venv .venv
.venv\Scripts\python -m pip install -i https://mirrors.aliyun.com/pypi/simple/ -r requirements.txt
set HF_ENDPOINT=https://hf-mirror.com
.venv\Scripts\python server.py
```

- 端口:`127.0.0.1:8601`
- 模型缓存:`%LOCALAPPDATA%\Temp\fastembed_cache`(下载一次,以后秒开)

## 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/health` | 健康检查 `{"status":"ok","model":"BAAI/bge-small-zh-v1.5"}` |
| POST | `/embed` | 批量向量化:入参 `{"texts":["句子1","句子2"]}` → `{"vectors":[[...]], "dim":512}` |

补充说明(与 `server.py` 实现一致):

- 服务只监听 `127.0.0.1`,不对外网开放,因此无需处理 CORS;
- 请求体同时兼容 `Content-Length` 与 `Transfer-Encoding: chunked` 两种编码(Java RestClient 默认走 chunked);
- 错误响应统一为 `{"error":"原因"}`:`404` 路径不存在、`400` texts 为空或类型非法、`500` 模型加载/推理异常;
- `dim` 为向量维度(当前模型 512),返回给调用方做校验;模型为进程内单例,首次请求才加载(懒加载)。

## 依赖

- Python 3.10+(本机 3.11)
- fastembed(API embedding 全不可用,本地方案是唯一可靠选择)
