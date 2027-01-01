FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 MPLCONFIGDIR=/tmp/matplotlib
RUN apt-get update && apt-get install -y --no-install-recommends fonts-noto-cjk \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir \
        boto3==1.37.18 \
        numpy \
        pandas \
        openpyxl \
        xlrd \
        matplotlib \
        scipy \
        Pillow \
        pyarrow
WORKDIR /work
RUN mkdir -p /workspace && chown 10001:10001 /workspace && chmod 0777 /workspace
COPY --chmod=555 runner.py uploader.py workspace_sync.py /opt/sandbox/
USER 10001:10001
ENTRYPOINT ["python3", "/opt/sandbox/runner.py"]
