FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
RUN pip install --no-cache-dir boto3==1.37.18
WORKDIR /work
COPY --chmod=555 runner.py uploader.py /opt/sandbox/
USER 10001:10001
ENTRYPOINT ["python3", "/opt/sandbox/runner.py"]
