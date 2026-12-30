# Stage 1: Build with Maven (Java 21 + Aliyun mirror)
FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /build

# Configure Aliyun Maven mirror for reliable builds
RUN mkdir -p /root/.m2 && cat <<'EOF' > /root/.m2/settings.xml
<settings>
  <mirrors>
    <mirror>
      <id>aliyun</id>
      <mirrorOf>central</mirrorOf>
      <name>Aliyun Maven Mirror</name>
      <url>https://maven.aliyun.com/repository/public</url>
    </mirror>
  </mirrors>
</settings>
EOF

COPY pom.xml .
RUN mvn dependency:go-offline -B

COPY src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Minimal Non-Root JRE 21 Runtime
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN sed -i 's/dl-cdn.alpinelinux.org/mirrors.aliyun.com/g' /etc/apk/repositories \
    # docker-cli 仅提供 Docker 客户端（不含 dockerd 引擎），供后端容器内子进程
    # 经挂载的宿主机 socket 拉起一次性代码沙箱容器；不安装 docker-engine 守护进程。
    && apk add --no-cache tzdata wget docker-cli \
    && cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && addgroup -S app && adduser -S app -G app

COPY --from=builder /build/target/*.jar /app/app.jar
RUN mkdir -p /app/data/kb/uploads && chown -R app:app /app

USER app
EXPOSE 8083
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -Dfile.encoding=UTF-8 -jar /app/app.jar"]
