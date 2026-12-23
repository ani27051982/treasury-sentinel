# Author: Animesh Kumar Dubey
# A payment rail and three feeds that do not exist: no real money moves anywhere in this project.
FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_NO_CACHE_DIR=1
RUN apt-get update && apt-get upgrade -y && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt && useradd --create-home --uid 10001 appuser \
    && mkdir /data && chown appuser /data && pip uninstall -y pip
COPY app ./app
USER 10001
EXPOSE 8091
CMD ["python", "-m", "app.rail"]
