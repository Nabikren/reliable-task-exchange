# syntax=docker/dockerfile:1
# Сборка: Node используется только на этапе build; runtime — nginx со статикой.
FROM node:22.22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY tsconfig.json tsconfig.node.json vite.config.ts index.html ./
COPY public ./public
COPY src ./src
ARG VITE_BACKEND_BASE_URL=/backend
ARG VITE_EMULATOR_BASE_URL=/emulator
ENV VITE_BACKEND_BASE_URL=${VITE_BACKEND_BASE_URL} \
    VITE_EMULATOR_BASE_URL=${VITE_EMULATOR_BASE_URL}
RUN npm run build

FROM nginx:1.30-alpine AS runtime
ENV BACKEND_UPSTREAM=http://backend:8080 \
    EMULATOR_UPSTREAM=http://emulator:8081
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
