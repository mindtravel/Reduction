"""Shared manifest checks used by the local release build and install stages."""
from release_protocol import (ANDROID_ASSET_KEYS, ANDROID_UPDATE_KEYS, assets, check_windows_package,
                              parse_android_update_manifest, parse_manifest, require, sha,
                              windows_release_name)
