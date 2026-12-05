@echo off
rem ============================================
rem 本地 embedding 微服务启动脚本
rem 首次运行会自动建虚拟环境并安装 fastembed(约 2 分钟)
rem 模型首次使用会从 hf-mirror 下载(约 100MB,缓存后秒开)
rem ============================================
cd /d %~dp0
rem 走 hf-mirror 镜像下载模型,解决国内访问 HuggingFace 慢/超时的问题
set HF_ENDPOINT=https://hf-mirror.com

rem 首次运行:.venv 不存在才建环境 + 装依赖;之后每次直接启动
if not exist .venv (
    rem 建独立虚拟环境,避免污染系统 Python
    echo [1/3] 创建虚拟环境...
    python -m venv .venv
    rem 用阿里云 PyPI 镜像安装 fastembed(约 2 分钟)
    echo [2/3] 安装依赖 fastembed(阿里云镜像)...
    .venv\Scripts\python -m pip install -i https://mirrors.aliyun.com/pypi/simple/ -r requirements.txt
)

rem 用虚拟环境中的解释器前台启动 HTTP 服务(端口 8601,关闭窗口即停止)
echo [3/3] 启动 embedding 服务: http://127.0.0.1:8601
.venv\Scripts\python server.py
