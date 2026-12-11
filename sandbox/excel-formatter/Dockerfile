FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PYTHONPATH=/opt/agent-sandbox

RUN groupadd -g 10001 sandbox && \
    useradd -u 10001 -g 10001 -m -s /bin/sh sandbox && \
    pip install --no-cache-dir xlsxwriter==3.2.2 boto3==1.37.18

WORKDIR /opt/agent-sandbox
COPY agent_excel_sdk /opt/agent-sandbox/agent_excel_sdk
COPY entrypoint.sh /opt/agent-sandbox/entrypoint.sh
COPY storage_helper.py /opt/agent-sandbox/storage_helper.py

RUN chmod 555 /opt/agent-sandbox/entrypoint.sh && \
    chmod -R a-w /opt/agent-sandbox

USER 10001:10001
ENTRYPOINT ["/opt/agent-sandbox/entrypoint.sh"]
