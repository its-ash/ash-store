STORE_ID := ash-store

.PHONY: run build catalog test analyze clean

run:
	flutter pub get && flutter run

build:
	flutter pub get && flutter build apk --release --target-platform android-arm64

catalog:
	python3 tools/build_catalog.py --out catalog.json

test:
	flutter test

analyze:
	flutter analyze

clean:
	flutter clean
	rm -rf dist

# deploy, release, bump, store-check, store-meta, version
include store.mk
