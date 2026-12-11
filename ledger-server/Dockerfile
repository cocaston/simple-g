FROM node:24-alpine
WORKDIR /app
COPY --chown=node:node .env.example config.mjs healthcheck.mjs package.json server.mjs auth.mjs api-auth.mjs api-v1.mjs ledger.mjs todos.mjs db.mjs account-admin.mjs app-updates.mjs speech.mjs admin.mjs backup-db.mjs core.test.mjs api.test.mjs ./
COPY --chown=node:node dist ./dist
COPY --chown=node:node clients ./clients
RUN mkdir -p /app/data && chown node:node /app/data
USER node
ENV NODE_ENV=production HOST=0.0.0.0
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s CMD ["node", "healthcheck.mjs"]
CMD ["node","server.mjs"]
