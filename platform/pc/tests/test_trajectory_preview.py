from pathlib import Path

import pytest

from pc.app.ui.trajectory_preview import read_trajectory


def test_track_keeps_relative_points_and_different_origins_separate(tmp_path: Path):
    track = tmp_path / "sensorlab-trajectory.csv"
    track.write_text(
        "mode,frame,origin_lat_deg,origin_lon_deg,series,source,utc_ms,x_m,y_m,gnss_accuracy_m\n"
        "hybrid,initial_heading,,,before_anchor,STEP,1,1,2,\n"
        "hybrid,enu,39,116,estimated,STEP,2,10,20,\n"
        "hybrid,enu,39,116,gnss,FIX,3,11,20,3\n"
        "hybrid,enu,40,116,estimated,STEP,4,12,22,\n"
        "hybrid,enu,39,116,gnss,FIX,5,nan,20,3\n",
        encoding="utf-8",
    )
    assert read_trajectory(track) == {
        ("initial_heading", "", ""): {"before_anchor": [(1.0, 2.0)]},
        ("enu", "39", "116"): {"estimated": [(10.0, 20.0)], "gnss": [(11.0, 20.0)]},
        ("enu", "40", "116"): {"estimated": [(12.0, 22.0)]},
    }


def test_unrelated_csv_is_rejected(tmp_path: Path):
    track = tmp_path / "other.csv"
    track.write_text("name,value\nA,1\n", encoding="utf-8")
    with pytest.raises(ValueError, match="SensorLab"):
        read_trajectory(track)


def test_online_projection_places_east_on_right_and_north_up():
    from pc.app.ui.osm_trajectory import enu_to_map

    center = enu_to_map(39.9, 116.4, 0, 0)
    east = enu_to_map(39.9, 116.4, 100, 0)
    north = enu_to_map(39.9, 116.4, 0, 100)
    assert east[0] > center[0]
    assert north[1] < center[1]
    assert east[1] == pytest.approx(center[1], abs=1e-9)
    assert north[0] == pytest.approx(center[0], abs=1e-9)
