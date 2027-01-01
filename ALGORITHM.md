# SunCheck Algorithm

SunCheck estimates real rooftop and balcony solar potential from a short camera sweep, accounting for trees, parapet walls, neighboring buildings, pigeon nets, and overhead balcony roofs.

```text
Live GPS + 9-Axis IMU ──► True-North 3×3 Pose Matrix R
                                      │
Camera Frame ──► Anti-Net Filter ──► Semantic Sky Segmentation + Anti-Glare
                                      │
                                      ▼
                     3D Ray Projection & Temporal Fusion
                           (72 × 18 Hemispherical Dome)
                                      │
                                      ▼
               Annual Solar Simulation (12 months × 15-min grid)
                                      │
                                      ▼
          Solar Score (0–100) · kWh · SVF · #1 Culprit · Raise-Stand Sim
```

---

## 1. Pose Estimation & True North

Instead of Euler angles (which suffer gimbal lock near 90° zenith), SunCheck tracks the camera orientation as a smoothed 3×3 orthonormal matrix `R` mapping device coordinates `(x_right, y_up, z_out_of_screen)` into world East–North–Up `(E, N, U)`.

```pseudo
function update_pose(sensor_rotation_vector, gps_location):
    R_mag = rotation_matrix_from_vector(sensor_rotation_vector)

    if has_magnetometer:
        declination = geomagnetic_declination(gps_location.lat, gps_location.lon, today)
        R_true = rotate_z(R_mag, declination)
    else:
        # Gyro-only device: block scanning until user runs optical Sun Lock
        require_sun_lock = true
        R_true = R_mag

    # Exponential smoothing directly in matrix space + Gram-Schmidt re-orthonormalization
    R_smooth = orthonormalize_columns(0.75 * R_smooth + 0.25 * R_true)
    return R_smooth

function sun_lock(R_smooth, gps_location, utc_now):
    # User aims center crosshair at the real sun to eliminate rebar/magnetic compass drift
    sun = solar_position_utc(gps_location.lat, gps_location.lon, utc_now)
    assert sun.elevation >= 2°
    azimuth_offset = wrap_360(sun.azimuth - heading_of(R_smooth))
    reset_sky_dome()
```

---

## 2. Per-Frame Sky & Obstruction Segmentation

Each camera frame is metered on the brightest sky region (spot auto-exposure + adaptive negative EV bias during glare), filtered to erase thin balcony netting, segmented semantically, and rescued from sun-disc glare.

```pseudo
function segment_frame(frame_rgb, R_smooth, fov, azimuth_offset, current_sun):
    # 1. Remove thin periodic wires / balcony pigeon nets while keeping sharp rooflines
    rgb_clean = separable_median_5x5(downsample(frame_rgb, 256x256))   # H5 then V5

    # 2. On-device semantic segmentation (ADE20K 150 classes -> 64×64 class map)
    class_map = run_segmentation_model(rgb_clean)
    for each pixel (x, y):
        label[x, y] = map_class(class_map[x, y])   # SKY | TREE | BUILDING

    # 3. Anti-glare sky rescue (sun flare often tricks networks into predicting "wall")
    sun_ray_dev = transpose(R_smooth) * enu_unit_vector(current_sun.az - azimuth_offset, current_sun.el)
    sun_pixel   = project_to_image(sun_ray_dev, fov)

    for each pixel (x, y) where label[x, y] != SKY:
        if is_sensor_clipped(rgb_clean[x, y])                              # bright sun core
           or (is_bright_glare_halo(rgb_clean[x, y]) and touches_sky_or_core(x, y))
           or (angular_distance((x, y), sun_pixel) <= 12° and luma(x, y) >= 215):
            label[x, y] = SKY

    glare_ratio = fraction_of_pixels_clipped_or_rescued(rgb_clean)
    ae_target   = centroid_of_brightest_sky_cluster(label, rgb_clean)      # drives next-frame Spot-AE
    return (label, glare_ratio, ae_target)
```

---

## 3. 3D Ray Projection & Sky Dome Fusion

The sky hemisphere is discretized into a **2D dome of `72 × 18` cells** (`5°` azimuth × `5°` elevation covering `0°..360°` and `0°..90°`). Each cell stores a state (`UNSEEN`, `SKY`, `TREE`, `BUILDING`, `INFERRED_SKY`, `INFERRED_BLOCKED`) and a temporal confidence counter `conf ∈ [-4, +4]`.

```pseudo
function fuse_frame_into_dome(dome, label_map, glare_ratio, R_smooth, fov, azimuth_offset):
    votes = zero_counters(72, 18)   # (sky, tree, building) per dome cell

    # 1. Exact pinhole 3D ray projection (camera looks along -z_dev)
    for each interior pixel (x, y) in label_map:
        dx = ((x + 0.5) / W - 0.5) * 2 * tan(fov.horizontal / 2)
        dy = (0.5 - (y + 0.5) / H) * 2 * tan(fov.vertical   / 2)
        (wx, wy, wz) = R_smooth * (dx, dy, -1)
        if wz < 0: continue                                                # below horizon

        az = wrap_360(atan2(wx, wy) + azimuth_offset)
        el = atan2(wz, hypot(wx, wy))
        votes[bin(az), bin(el)][label_map[x, y]] += 1

    # 2. Glare-aware temporal confidence voting
    obs_step = -1 if glare_ratio >= 0.12 else -2
    sky_step = +2

    for each azimuth bin ab in 0..71:
        for each elevation bin eb in 0..17 where votes[ab, eb].total > 0:
            is_sky = votes[ab, eb].sky >= (votes[ab, eb].tree + votes[ab, eb].building)
            dome.conf[ab, eb] = clamp(dome.conf[ab, eb] + (sky_step if is_sky else obs_step), -4, +4)

            if dome.conf[ab, eb] > 0:
                dome.cell[ab, eb] = SKY
            else if dome.conf[ab, eb] < 0:
                # Preserve confirmed BUILDING vs TREE if current frame had only sky jitter
                dome.cell[ab, eb] = dominant_obstruction(votes[ab, eb], fallback=dome.cell[ab, eb])

        # 3. Physical continuation above the camera's top edge up to 90° zenith
        top_el = highest_observed_elevation_bin(ab)
        top_is_sky = (dome.cell[ab, top_el] == SKY)
        for eb in (top_el + 1)..17:
            if top_is_sky:
                if dome.cell[ab, eb] in {TREE, BUILDING}: break            # never erase an observed roof/canopy
                dome.cell[ab, eb] = INFERRED_SKY
            else:
                if dome.cell[ab, eb] == SKY: break                         # never erase observed open sky above
                if not (glare_ratio >= 0.12 and dome.cell[ab, eb] == INFERRED_SKY):
                    dome.cell[ab, eb] = INFERRED_BLOCKED

# Scanning unlocks results only once >= 85% of sun-bearing azimuths are observed.
# Any remaining unseen cell resolves from its nearest observed azimuth neighbor across 360°
# (conservatively preferring blocked on equidistant ties).
```

---

## 4. Annual Solar Simulation & Diagnostics

### 4.1 Panel Geometry & Sky View Factor (SVF)
```pseudo
tilt_deg     = clamp(|lat|, 10°, 45°)                 # minimum 10° for rainwater self-cleaning
panel_az_deg = 180° if lat >= 0 else 0°               # face equator

# Fraction of diffuse sky hemisphere visible to the tilted panel (solid-angle & AOI weighted)
panel_svf = sum_{ab, eb where open(ab, eb)} [ max(0, cos_aoi(ab, eb, tilt, panel_az)) * Δsin(el) ]
          / sum_{all ab, eb}                [ max(0, cos_aoi(ab, eb, tilt, panel_az)) * Δsin(el) ]
```

### 4.2 Clear-Sky Annual Energy & Solar Score
```pseudo
function evaluate_solar_potential(dome, lat, system_kw, stand_raise_m, obstacle_dist_m):
    effective_dome = apply_stand_raise(dome, stand_raise_m, obstacle_dist_m)
    panel_svf      = tilted_sky_view_factor(effective_dome, tilt_deg, panel_az_deg)

    ideal_wh  = 0
    actual_wh = 0
    sector_loss_wh[0..7] = 0

    for month m in 1..12 (using mid-month day_of_year, weighted by days_in_month[m]):
        for solar_hour t in 02:00..22:00 step 15 min:
            sun = solar_position(lat, mid_doy[m], t)  # NOAA / Spencer Fourier declination + atan2 azimuth
            if sun.elevation <= 1°: continue

            # Kasten–Young air mass + Meinel clear-sky irradiance
            (dni, dhi)  = clear_sky_irradiance(sun.elevation, mid_doy[m])
            direct_poa  = dni * cos_aoi(sun, tilt_deg, panel_az_deg)
            diffuse_poa = dhi * (1 + cos(tilt_deg)) / 2                    # Liu–Jordan isotropic sky

            ideal_poa = direct_poa + diffuse_poa
            blocked   = effective_dome.is_blocked(sun.azimuth, sun.elevation)

            # Direct beam drops to 0 when shaded; diffuse scales by visible sky fraction
            actual_poa = (diffuse_poa * panel_svf) if blocked else (direct_poa + diffuse_poa * panel_svf)

            step_weight = 0.25 * days_in_month[m]
            ideal_wh   += ideal_poa  * step_weight
            actual_wh  += actual_poa * step_weight

            if blocked:
                sector = compass_octant(sun.azimuth)                       # N, NE, E, SE, S, SW, W, NW
                sector_loss_wh[sector] += (ideal_poa - actual_poa) * step_weight

    solar_score = round(100 * actual_wh / ideal_wh)
    annual_kwh  = (actual_wh / 1000) * system_kw * REAL_WORLD_DERATE       # ~0.58 (clouds, temp, dust, inverter)
    culprit     = argmax_sector(sector_loss_wh)                            # if >= 2% annual loss
    return (solar_score, annual_kwh, panel_svf, culprit)
```

### 4.3 Raise-Panel Stand Simulator (`apply_stand_raise`)
Raising the mounting stand by `Δh` meters for obstacles at horizontal distance `d` affects ground obstacles and overhead roofs oppositely:

```pseudo
function apply_stand_raise(dome, Δh, d):
    for each azimuth column ab:
        if entire column is solid wall (0°..90°):
            keep 100% blocked                                              # raising cannot shine through a wall

        # Ground-rising obstruction (tree, parapet, neighboring building) shrinks in angular height:
        new_lower_el = atan2(max(0, d * tan(old_lower_el) - Δh), d)

        # Overhead ceiling / balcony roof above open sky drops closer to the panel (blocks MORE sky):
        if column has overhead ceiling starting at old_ceil_el:
            new_ceil_el = atan2(d * tan(old_ceil_el) - Δh, d)
            if new_ceil_el <= new_lower_el:
                mark entire column blocked                                 # panel raised into/above ceiling
            else:
                open sky only in [new_lower_el, new_ceil_el)
        else:
            open sky in [new_lower_el, 90°]
```
