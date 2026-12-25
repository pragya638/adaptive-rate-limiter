FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
ARG VITE_API_BASE_URL=""
ARG VITE_ML_HEALTH_URL="/ml/health"
ARG VITE_API_KEY_HEADER="X-API-Key"
ENV VITE_API_BASE_URL=$VITE_API_BASE_URL
ENV VITE_ML_HEALTH_URL=$VITE_ML_HEALTH_URL
ENV VITE_API_KEY_HEADER=$VITE_API_KEY_HEADER
RUN npm run build

FROM nginx:1.27.5-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
