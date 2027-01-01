FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 HOME=/tmp MPLCONFIGDIR=/tmp/matplotlib
RUN apt-get update && apt-get install -y --no-install-recommends \
        fonts-noto-cjk \
        pandoc \
        libreoffice-writer-nogui \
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
        pyarrow \
        python-docx \
        python-pptx \
        reportlab
ENV XDG_CONFIG_HOME=/tmp/.config XDG_CACHE_HOME=/tmp/.cache
WORKDIR /work
RUN useradd -u 10001 -d /tmp -M -s /bin/sh sandbox \
    && mkdir -p /workspace && chown 10001:10001 /workspace && chmod 0777 /workspace
COPY --chmod=555 runner.py uploader.py /opt/sandbox/
USER 10001:10001
ENTRYPOINT ["python3", "/opt/sandbox/runner.py"]
