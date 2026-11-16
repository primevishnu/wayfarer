FROM node:22-alpine
WORKDIR /app
COPY server ./server
RUN mkdir /data && chown node:node /data
USER node
ENV STATE_FILE=/data/pair.json
CMD ["node","server/index.mjs"]
