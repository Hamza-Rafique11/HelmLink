FROM node:22-alpine
WORKDIR /app/server
COPY server/package.json ./
RUN npm install --omit=dev
COPY server/src ./src
COPY web ../web
ENV NODE_ENV=production
ENV PORT=8080
ENV DB_PATH=/data/helmlink.db
EXPOSE 8080
CMD ["node", "--no-warnings", "src/index.js"]
