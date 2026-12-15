# syntax=docker/dockerfile:1
FROM node:22-bookworm-slim AS frontend
WORKDIR /build/admin
COPY admin/package.json admin/package-lock.json ./
RUN npm ci --ignore-scripts --no-audit --no-fund
COPY admin/index.html admin/tsconfig.json admin/vite.config.ts ./
COPY admin/src/ ./src/
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /build/server
COPY server/pom.xml ./
COPY server/src/ ./src/
COPY mobile/ /build/mobile/
COPY --from=frontend /build/admin/dist/ /build/admin/dist/
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp package

FROM eclipse-temurin:21-jre-noble AS runtime
RUN sed -i 's,http://,https://,g' /etc/apt/sources.list.d/ubuntu.sources \
    && apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 openssl aapt apksigner curl \
    && apt-get clean && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 12010 dist && useradd --uid 12010 --gid dist --no-create-home dist \
    && install -d -o dist -g dist /packages /service
WORKDIR /service
COPY --chown=12010:12010 --chmod=0444 scripts/inspect_package.py /service/inspect_package.py
ENV BIND_ADDRESS=0.0.0.0 PORT=8081 STORAGE=/packages INSPECTOR=/service/inspect_package.py APPLE_ROOTS=/service/apple-roots.pem
USER 12010:12010
ENTRYPOINT ["java","-XX:MaxRAMPercentage=40","-jar","/service/app.jar"]

# 已在本机构建并校验依赖时可直接打包，避免重复下载。
FROM runtime AS local
COPY --chown=12010:12010 --chmod=0444 deploy/apple-roots.pem ./apple-roots.pem
COPY --chown=12010:12010 --chmod=0444 server/target/distribution-*.jar ./app.jar

FROM runtime AS certificates
# 预建可遍历目录，避免 COPY 把文件的只读权限应用到新建的父目录。
RUN mkdir -p /service/scripts /service/deploy
COPY --chown=12010:12010 --chmod=0444 scripts/apple-roots.py /service/scripts/apple-roots.py
RUN python3 /service/scripts/apple-roots.py

FROM runtime AS source
COPY --from=certificates --chown=12010:12010 --chmod=0444 /service/deploy/apple-roots.pem ./apple-roots.pem
COPY --from=backend --chown=12010:12010 --chmod=0444 /build/server/target/distribution-*.jar ./app.jar
