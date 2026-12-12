"""Extract only L0/L1 terrain from a closed, checkpointed DH 3.3.4 V2 world."""
import sqlite3
import struct
import sys
from pathlib import Path

source = Path(sys.argv[1]).resolve(strict=True)
if Path(str(source) + "-wal").exists() and Path(str(source) + "-wal").stat().st_size:
    raise ValueError("Use a checkpointed archive")
db = sqlite3.connect(source.as_uri() + "?mode=ro&immutable=1", uri=True)
query = """SELECT DetailLevel,PosX,PosZ,DataFormatVersion,CompressionMode,Mapping,ColumnGenerationStep,
                  Data,NorthAdjData,SouthAdjData,EastAdjData,WestAdjData
           FROM FullData WHERE DetailLevel IN (0,1) ORDER BY DetailLevel,PosX,PosZ"""
with open(sys.argv[2], "wb") as out:
    for level, x, z, version, mode, *blobs in db.execute(query):
        if (version, mode) != (2, 4):
            raise ValueError((version, mode))
        out.write(struct.pack(">bii", level, x, z))
        for blob in blobs:
            out.write(struct.pack(">i", len(blob)))
            out.write(blob)
    out.write(b"\xff")
