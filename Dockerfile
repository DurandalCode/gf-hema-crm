FROM python:3.13-slim
WORKDIR /app
COPY pyproject.toml ./
COPY hemacrm ./hemacrm
RUN pip install --no-cache-dir .
ENV HEMA_DB=/data/hema.db ADMIN_HOST=0.0.0.0 PYTHONUNBUFFERED=1
CMD ["python", "-m", "hemacrm", "run"]
