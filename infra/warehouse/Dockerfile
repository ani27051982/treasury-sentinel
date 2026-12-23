# Author: Animesh Kumar Dubey
# Stands in for Snowflake on your own computer: fakesnow answers its protocol on top of DuckDB. A real
# deployment sets SNOWFLAKE_ACCOUNT and the other settings instead, and runs none of this.
FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1
RUN pip install --no-cache-dir "fakesnow[server]>=0.11.10,<1" && useradd --create-home --uid 10001 appuser \
    && mkdir /data && chown appuser /data
COPY prepare.py /prepare.py
USER 10001
EXPOSE 8020
HEALTHCHECK --interval=5s --timeout=10s --retries=20 CMD ["python", "/prepare.py"]
CMD ["fakesnow", "-s", "--host", "0.0.0.0", "-p", "8020", "-d", "/data"]
