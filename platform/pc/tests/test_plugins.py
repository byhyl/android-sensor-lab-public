"""Processing 插件契约与注册表测试。"""

from __future__ import annotations

import pytest

from pc.app.core.tasks import RunContext, TaskResult
from pc.app.processing.plugin import (
    BaseProcessingPlugin,
    PluginRegistry,
    PluginRegistryError,
    ProcessingPlugin,
)
from pc.app.projects import DatasetRecord


def make_dataset(workdir) -> DatasetRecord:
    return DatasetRecord(
        dataset_id="S_TEST_001",
        kind="session",
        source="zip:test.zip",
        imported_at="2026-12-04T00:00:00Z",
        path=str(workdir / "datasets" / "S_TEST_001"),
        file_count=1,
        total_bytes=10,
        manifest_schema="sensorlab.session/v1",
        source_hash="abc123",
    )


class FakePlugin:
    plugin_id = "fake.quality"
    name = "假质量插件"
    version = "0.1.0"
    input_kinds = {"session"}
    output_kinds = {"quality"}

    def default_params(self):
        return {"threshold": 1.0}

    def validate(self, dataset, params):
        errors = []
        if dataset is None:
            errors.append("缺少数据集")
        if params.get("threshold", 0) <= 0:
            errors.append("threshold 必须为正")
        return errors

    def run(self, ctx, dataset, params):
        path = ctx.output_path("quality.json")
        path.write_text('{"ok": true}', encoding="utf-8")
        return TaskResult.success(outputs=[ctx.relative_path(path)])


class AlphaPlugin(FakePlugin):
    plugin_id = "alpha"


class EchoPlugin(BaseProcessingPlugin):
    plugin_id = "builtin.echo"
    name = "Echo"
    version = "1.0.0"
    input_kinds = frozenset({"session"})
    output_kinds = frozenset({"report"})

    def run(self, ctx, dataset, params):
        return TaskResult.success(message="echo")


def test_registry_register_get_list_find():
    registry = PluginRegistry()
    plugin = FakePlugin()
    assert registry.register(plugin) is plugin
    alpha = registry.register(AlphaPlugin())

    assert registry.get("fake.quality") is plugin
    assert registry.get("missing") is None
    assert [item.plugin_id for item in registry.list()] == ["alpha", "fake.quality"]
    assert registry.find_by_input("session") == [alpha, plugin]
    assert registry.find_by_input("calibration") == []
    assert registry.find_by_input("") == []
    assert len(registry) == 2
    assert "fake.quality" in registry
    assert isinstance(plugin, ProcessingPlugin)
    assert isinstance(alpha, ProcessingPlugin)


def test_registry_rejects_duplicate_and_invalid_plugins():
    registry = PluginRegistry()
    registry.register(FakePlugin())
    with pytest.raises(ValueError):
        registry.register(FakePlugin())
    assert len(registry) == 1

    class NoIdPlugin:
        plugin_id = ""

    with pytest.raises(PluginRegistryError):
        registry.register(NoIdPlugin())

    class MissingRun:
        plugin_id = "broken.no-run"

    with pytest.raises(PluginRegistryError):
        registry.register(MissingRun())


def test_plugin_validate_and_run(workdir):
    plugin = FakePlugin()
    dataset = make_dataset(workdir)
    assert plugin.default_params() == {"threshold": 1.0}
    assert len(plugin.validate(None, {})) == 2
    assert plugin.validate(dataset, {"threshold": 2}) == []

    ctx = RunContext("run-plugin-1", workdir / "runs" / "run-plugin-1")
    try:
        result = plugin.run(ctx, dataset, {"threshold": 2})
        assert result.ok is True
        assert (ctx.outputs_dir / "quality.json").exists()
    finally:
        ctx.close()


def test_base_plugin_defaults_and_protocol(workdir):
    plugin = EchoPlugin()
    dataset = make_dataset(workdir)
    assert isinstance(plugin, ProcessingPlugin)
    assert plugin.default_params() == {}
    assert plugin.validate(dataset, {}) == []
    assert plugin.validate(None, {}) == ["缺少输入数据集"]

    registry = PluginRegistry()
    registry.register(plugin)
    assert registry.find_by_input("session") == [plugin]
