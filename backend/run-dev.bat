@echo off
rem 后端启动脚本（开发用）：自动读取当前目录或上级目录 .env（如存在），也可直接通过环境变量注入 GLM_API_KEY / DB_PASSWORD
setlocal
if exist "%~dp0.env" (
    for /f "usebackq eol=# tokens=1,* delims==" %%a in ("%~dp0.env") do if not "%%a"=="" set "%%a=%%b"
)
if exist "%~dp0..\.env" (
    for /f "usebackq eol=# tokens=1,* delims==" %%a in ("%~dp0..\.env") do if not "%%a"=="" set "%%a=%%b"
)
if "%GLM_API_KEY%"=="" (
    echo [提示] 未检测到 GLM_API_KEY 环境变量，请先执行 set GLM_API_KEY=your_key 或在 .env 中配置
)
cd /d "%~dp0"
call mvn.cmd spring-boot:run
