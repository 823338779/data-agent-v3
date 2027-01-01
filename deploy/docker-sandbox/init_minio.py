"""Initialize the Docker sandbox development bucket without replacing unrelated lifecycle rules."""
import os
import time

import boto3
from botocore.exceptions import ClientError, EndpointConnectionError

bucket = os.getenv("S3_BUCKET", "data-agent-exports")
client = boto3.client("s3", endpoint_url=os.environ["S3_ENDPOINT"], region_name="us-east-1",
                      aws_access_key_id=os.environ["S3_ACCESS_KEY"],
                      aws_secret_access_key=os.environ["S3_SECRET_KEY"])
for attempt in range(30):
    try:
        client.head_bucket(Bucket=bucket)
        break
    except EndpointConnectionError:
        if attempt == 29:
            raise
        time.sleep(1)
    except ClientError as error:
        if error.response["ResponseMetadata"]["HTTPStatusCode"] != 404:
            raise
        client.create_bucket(Bucket=bucket)
        break

try:
    rules = client.get_bucket_lifecycle_configuration(Bucket=bucket)["Rules"]
except ClientError as error:
    if error.response["Error"]["Code"] != "NoSuchLifecycleConfiguration":
        raise
    rules = []

rule = {"ID": "sandbox-output-7d", "Filter": {"Prefix": "sandbox/"},
        "Status": "Enabled", "Expiration": {"Days": 7}}
if not any(item["ID"] == rule["ID"] for item in rules):
    client.put_bucket_lifecycle_configuration(Bucket=bucket, LifecycleConfiguration={"Rules": rules + [rule]})
saved = client.get_bucket_lifecycle_configuration(Bucket=bucket)["Rules"]
if not any(item.get("ID") == rule["ID"] and item.get("Filter", {}).get("Prefix") == "sandbox/"
           and item.get("Status") == "Enabled" and item.get("Expiration", {}).get("Days") == 7 for item in saved):
    raise RuntimeError("Check existing lifecycle rule sandbox-output-7d")
print("Verified sandbox/ lifecycle: 7 days")
