FROM postgres:16-alpine

RUN apk add --no-cache python3 curl

WORKDIR /app
COPY ops-agent/app.py /app/app.py

RUN mkdir -p /backups

EXPOSE 8098
HEALTHCHECK --interval=15s --timeout=5s --start-period=15s --retries=5 \
  CMD curl -fsS http://localhost:8098/ops/health || exit 1

ENTRYPOINT ["python3", "-u", "/app/app.py"]
