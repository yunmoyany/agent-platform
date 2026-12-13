# Stage 1: Build Vue 3 SPA
FROM node:22-alpine AS builder
WORKDIR /build

COPY package.json package-lock.json* ./
RUN npm config set registry https://registry.npmmirror.com && npm ci --no-audit --no-fund

COPY . .
RUN npm run build

# Stage 2: Nginx Reverse Proxy + SPA Static Server
FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=builder /build/dist /usr/share/nginx/html
EXPOSE 80
CMD ["nginx", "-g", "daemon off;"]
