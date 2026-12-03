import argparse
import hashlib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


ENGINES = {
    'speech': ('libonnxruntime.so', 'libsherpa-onnx-jni.so'),
    'ledger': ('libc++_shared.so', 'libggml-base.so', 'libggml-cpu.so', 'libggml.so', 'libllama.so', 'libllama_jni.so'),
}
LICENSES = {
    'speech': ('sherpa-onnx-apache-2.0.txt', 'onnx-runtime-mit.txt', 'onnx-runtime-third-party.txt'),
    'ledger': ('llama-android-mit.txt', 'llama-cpp-mit.txt'),
}


def add_entry(output, name, data):
    output.writestr(ZipInfo(name), data, compress_type=ZIP_DEFLATED, compresslevel=9)


def main():
    parser = argparse.ArgumentParser(description='Package ARM64 native engines from a bundled Suiji APK.')
    parser.add_argument('apk', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    with ZipFile(args.apk) as apk:
        missing = [name for names in ENGINES.values() for name in names if f'lib/arm64-v8a/{name}' not in apk.namelist()]
        if missing:
            parser.error('APK must contain both engines; missing ' + ', '.join(missing))
        for engine, names in ENGINES.items():
            target = args.output / f'{engine}-engine-arm64-v8a.zip'
            with ZipFile(target, 'x', compression=ZIP_DEFLATED, compresslevel=9) as output:
                hashes = []
                for name in names:
                    content = apk.read(f'lib/arm64-v8a/{name}')
                    add_entry(output, name, content)
                    hashes.append(f'{hashlib.sha256(content).hexdigest()}  {name}\n')
                add_entry(output, 'SHA256SUMS', ''.join(hashes))
                for name in LICENSES[engine]:
                    add_entry(output, f'licenses/{name}', apk.read(f'assets/licenses/{name}'))
            print(f'{target.name} {target.stat().st_size} {hashlib.sha256(target.read_bytes()).hexdigest()}')


if __name__ == '__main__':
    main()
