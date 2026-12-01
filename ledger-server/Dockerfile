FROM node:24-alpine
WORKDIR /app
COPY --chown=node:node package.json server.mjs auth.mjs api-auth.mjs api-v1.mjs ledger.mjs db.mjs admin.mjs backup-db.mjs core.test.mjs api.test.mjs ./
COPY --chown=node:node dist ./dist
COPY --chown=node:node clients ./clients
RUN mkdir -p /app/data && chown node:node /app/data
USER node
ENV NODE_ENV=production HOST=0.0.0.0 PORT=4180 DB_PATH=/app/data/suiji.sqlite
EXPOSE 4180
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s CMD node -e "fetch('http://127.0.0.1:4180/api/health').then(r=>{if(!r.ok)process.exit(1)}).catch(()=>process.exit(1))"
CMD ["node","server.mjs"]
