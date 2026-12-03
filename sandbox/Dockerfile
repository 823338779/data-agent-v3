FROM python:3.12-slim
RUN pip install --no-cache-dir python-docx==1.2.0 python-pptx==1.0.2
COPY render.py /opt/render.py
USER 65534:65534
ENTRYPOINT ["python", "-IB", "/opt/render.py"]
