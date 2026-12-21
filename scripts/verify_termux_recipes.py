from pathlib import Path

TERMUX_ROOT = Path("termux")
TUR_ROOT = Path("tur")

TERMUX_RECIPES = {
    "clang": "packages/libllvm/clang.subpackage.sh",
    "cmake": "packages/cmake/build.sh",
    "git": "packages/git/build.sh",
    "sqlite3-cli": "packages/libsqlite/sqlite.subpackage.sh",
    "jq": "packages/jq/build.sh",
    "python-lxml": "packages/python-lxml/build.sh",
    "python-pandas": "packages/python-pandas/build.sh",
    "python-scipy": "packages/python-scipy/build.sh",
    "matplotlib": "packages/matplotlib/build.sh",
    "python-msgpack": "packages/python-msgpack/build.sh",
    "python-grpcio": "packages/python-grpcio/build.sh",
    "python-brotli": "packages/python-brotli/build.sh",
    "python-bcrypt": "packages/python-bcrypt/build.sh",
    "python-pycryptodomex": "packages/python-pycryptodomex/build.sh",
    "python-apsw": "packages/python-apsw/build.sh",
    "python-torch": "packages/python-torch/build.sh",
    "python-torchvision": "packages/python-torchvision/build.sh",
    "python-tflite-runtime": "packages/python-tflite-runtime/build.sh",
}

for package, relative_path in TERMUX_RECIPES.items():
    path = TERMUX_ROOT / relative_path
    assert path.is_file(), f"Missing official Termux recipe for {package}: {path}"
    print(f"TERMUX OK {package}: {relative_path}")

polars_recipe = TUR_ROOT / "tur/python-polars/build.sh"
assert polars_recipe.is_file(), f"Missing TUR Polars recipe: {polars_recipe}"
print("TUR OK polars: tur/python-polars/build.sh")

# Deliberately fail if scikit-learn appears in either repository until an
# Android ARM64/Python 3.14 prebuilt route is reviewed and explicitly enabled.
for root, candidate in (
    (TERMUX_ROOT, "packages/python-scikit-learn"),
    (TUR_ROOT, "tur/python-scikit-learn"),
):
    assert not (root / candidate).exists(), (
        f"Unexpected scikit-learn recipe appeared at {root / candidate}; review "
        "its ABI, Python version, and prebuilt status before enabling it."
    )
print("BLOCKED as expected: no verified official Termux/TUR scikit-learn recipe")
