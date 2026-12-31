# Vendored Upstream: tinyasr

- **Repository**: https://github.com/dkaraush/tinyasr
- **Pinned Commit**: `c2e03f26442ab2e4b9e14c3919a85eede2f86d84`
- **License**: Apache License 2.0 (see `vendor/tinyasr/LICENSE`)
- **VAD Attribution**: Silero VAD (MIT)
- **Model Training Attribution**: YODAS v3 (ESPnet, CC BY 3.0)

Only the pure Rust inference library (`src/`, `include/`, `Cargo.toml`, `LICENSE`) is vendored here (~750 KB, zero external crate dependencies). Pre-trained model files (`.tzf.gz`, `silero_vad.onnx.gz`, `tinypar.tpar.gz`) are fetched at build time by `tools/fetch_tinyasr_models.py` and are not committed to Git.
