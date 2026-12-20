// Utilities OFFICIAL_PLUGIN live fixture.
import dev.rubentxu.pipeline.v2.sdk.utilities.step.zipFiles
import dev.rubentxu.pipeline.v2.sdk.utilities.step.unzip

pipeline {
    stages {
        stage("zip-slip-defense") {
            // 1) Create a benign zip via the typed Step. The source
            sh("echo 'benign' > abcdefghijklmn")
            zipFiles(
                path = "build/utils/malicious.zip",
                paths = listOf("abcdefghijklmn"),
                overwrite = true,
            )

            // 2) Splice the entry name in BOTH the local file header
            sh("""
                python3 - <<'PY'
import struct
p = 'build/utils/malicious.zip'
data = bytearray(open(p, 'rb').read())
assert data[0:4] == b'PK\x03\x04', 'expected LFH at offset 0, got ' + repr(bytes(data[0:4]))
fixed_lfh = 30
orig_name_len = struct.unpack('<H', data[26:28])[0]
new_name = b'../escaped.txt'
new_name_len = len(new_name)
assert orig_name_len == new_name_len, (
    f'LFH name length {orig_name_len} != {new_name_len}; rerun after a clean'
)
# Patch LFH name in-place.
data[fixed_lfh:fixed_lfh + new_name_len] = new_name
# Patch EOCD offset (no delta in length -> unchanged, but read it for
# the assertion so the splice stays auditable).
eocd = data.rfind(b'PK\x05\x06')
cd_offset = struct.unpack('<I', data[eocd + 16:eocd + 20])[0]
# Patch CDH name in-place (same length, same alignment).
assert data[cd_offset:cd_offset + 4] == b'PK\x01\x02', 'CDH signature missing'
cdh_name_len = struct.unpack('<H', data[cd_offset + 28:cd_offset + 30])[0]
assert cdh_name_len == new_name_len, f'CDH name length {cdh_name_len} != {new_name_len}'
data[cd_offset + 46:cd_offset + 46 + new_name_len] = new_name
open(p, 'wb').write(bytes(data))
print('Spliced entry name:', repr(new_name), '(in both LFH and CDH)')
PY
            """.trimIndent())

            // 3) Attempt the extract. The handler MUST raise a typed
            unzip(path = "build/utils/malicious.zip")
        }
    }
}
