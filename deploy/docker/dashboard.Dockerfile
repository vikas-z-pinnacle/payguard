# dashboard-web: static build served by nginx, which also proxies the BFF paths to api-gateway
# (same origin, so the SameSite=Strict session cookie works; ADR-0027 §7).
#   docker build -f deploy/docker/dashboard.Dockerfile -t payguard/dashboard-web .
FROM node:22-alpine AS build
WORKDIR /app
COPY dashboard-web/package.json dashboard-web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY dashboard-web/ ./
RUN npx vite build

FROM nginx:1.31-alpine
COPY deploy/docker/nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
ENV GATEWAY_UPSTREAM=api-gateway:8080
EXPOSE 8080
