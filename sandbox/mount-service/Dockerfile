FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
RUN apt-get update && apt-get install -y --no-install-recommends fuse3 rclone ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && sed -i 's/^#user_allow_other/user_allow_other/' /etc/fuse.conf
WORKDIR /opt/mount-service
COPY state.py rclone_manager.py server.py cli.py /opt/mount-service/
EXPOSE 8443
ENTRYPOINT ["python3", "/opt/mount-service/server.py"]
