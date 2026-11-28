"""python -m fieldcapture_backend.export_schema -> writes schema/job_record.schema.json"""

from .records import write_schema

if __name__ == "__main__":
    print(f"wrote {write_schema()}")
