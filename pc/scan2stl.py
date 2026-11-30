#!/usr/bin/env python3
"""
scan2stl.py — แปลงชุดภาพจากแอป Scan3D เป็นไฟล์ STL พร้อมพิมพ์ 3 มิติ

ขั้นตอน
  1) Photogrammetry ด้วย COLMAP  (ภาพ → point cloud → mesh)
  2) ทำความสะอาด mesh: ตัดพื้นโต๊ะออก, จัดให้ตั้งตรง, ทำฐานเรียบ, เก็บชิ้นใหญ่สุด, อุดรู
  3) ปรับขนาดเป็นมิลลิเมตรจริง แล้วส่งออก STL

ตัวอย่าง
  python scan2stl.py scan_20261130_180000.zip --height-mm 85 -o figure.stl
  python scan2stl.py --mesh model.obj --size-mm 120 -o model.stl       (ใช้ mesh จากโปรแกรมอื่น)

ต้องมี:  pip install trimesh numpy scipy
         COLMAP (https://colmap.github.io) + การ์ดจอ NVIDIA (CUDA) สำหรับขั้น dense
"""
import argparse
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

import numpy as np
import trimesh

IMG_EXT = {".jpg", ".jpeg", ".png"}


# ---------------------------------------------------------------- 1) Photogrammetry
def collect_images(src: Path, work: Path) -> Path:
    """แตก ZIP (ถ้าเป็น ZIP) แล้วรวมภาพไว้โฟลเดอร์เดียว"""
    img_dir = work / "images"
    img_dir.mkdir(parents=True, exist_ok=True)
    if src.is_file() and src.suffix.lower() == ".zip":
        with zipfile.ZipFile(src) as z:
            for info in z.infolist():
                name = Path(info.filename).name
                if Path(name).suffix.lower() in IMG_EXT and not info.is_dir():
                    with z.open(info) as fi, open(img_dir / name, "wb") as fo:
                        shutil.copyfileobj(fi, fo)
    elif src.is_dir():
        for f in src.rglob("*"):
            if f.suffix.lower() in IMG_EXT:
                shutil.copy2(f, img_dir / f.name)
    else:
        sys.exit(f"ไม่พบไฟล์/โฟลเดอร์: {src}")
    n = len(list(img_dir.iterdir()))
    print(f"[1/3] พบภาพ {n} ภาพ")
    if n < 20:
        sys.exit("ภาพน้อยเกินไป (ควรมีอย่างน้อย 30–40 ภาพ)")
    return img_dir


def run_colmap(colmap: str, img_dir: Path, work: Path, quality: str, use_gpu: bool) -> Path:
    if shutil.which(colmap) is None and not Path(colmap).exists():
        sys.exit(
            f"ไม่พบ COLMAP ('{colmap}')\n"
            "  • ดาวน์โหลด: https://github.com/colmap/colmap/releases (Windows: ตัวที่มี -cuda)\n"
            "  • หรือระบุตำแหน่งด้วย --colmap C:\\COLMAP\\COLMAP.bat"
        )
    cmd = [
        colmap, "automatic_reconstructor",
        "--workspace_path", str(work),
        "--image_path", str(img_dir),
        "--data_type", "individual",
        "--quality", quality,
        "--single_camera", "1",
        "--dense", "1",
        "--mesher", "poisson",
        "--use_gpu", "1" if use_gpu else "0",
    ]
    print("[1/3] กำลังรัน COLMAP (อาจใช้เวลา 10–60 นาที)…\n      " + " ".join(cmd))
    res = subprocess.run(cmd)
    mesh = work / "dense" / "0" / "meshed-poisson.ply"
    if res.returncode != 0 or not mesh.exists():
        sys.exit(
            "COLMAP สร้าง mesh ไม่สำเร็จ\n"
            "  • ขั้น dense ต้องใช้การ์ดจอ NVIDIA (CUDA)\n"
            "  • ถ้าไม่มี ให้ใช้ Meshroom / RealityScan / KIRI Engine สร้าง mesh\n"
            "    แล้วรันสคริปต์นี้ด้วย --mesh <ไฟล์.obj/.ply> เพื่อทำความสะอาดและแปลงเป็น STL"
        )
    return mesh


# ---------------------------------------------------------------- 2) Clean-up
def ransac_plane(pts: np.ndarray, thr: float, iters: int = 800, seed: int = 0):
    """หาระนาบที่มีจุดอยู่มากที่สุด (พื้นโต๊ะ) คืนค่า (normal, d, inlier_ratio) โดย n·x + d = 0"""
    rng = np.random.default_rng(seed)
    best = (None, None, 0)
    for _ in range(iters):
        a, b, c = pts[rng.choice(len(pts), 3, replace=False)]
        n = np.cross(b - a, c - a)
        norm = np.linalg.norm(n)
        if norm < 1e-12:
            continue
        n /= norm
        d = -n.dot(a)
        cnt = int((np.abs(pts @ n + d) < thr).sum())
        if cnt > best[2]:
            best = (n, d, cnt)
    n, d, cnt = best
    if n is None:
        return None, None, 0.0
    # ปรับระนาบให้แม่นขึ้นด้วย least squares จาก inliers
    inl = pts[np.abs(pts @ n + d) < thr]
    centroid = inl.mean(axis=0)
    _, _, vt = np.linalg.svd(inl - centroid, full_matrices=False)
    n2 = vt[-1]
    if n2.dot(n) < 0:
        n2 = -n2
    return n2, -n2.dot(centroid), cnt / len(pts)


def keep_main_part(mesh: trimesh.Trimesh, min_ratio: float = 0.03) -> trimesh.Trimesh:
    parts = mesh.split(only_watertight=False)
    if len(parts) <= 1:
        return mesh
    parts = sorted(parts, key=lambda p: p.area, reverse=True)
    keep = [p for p in parts if p.area >= parts[0].area * min_ratio]
    print(f"      เก็บ {len(keep)} ชิ้น จาก {len(parts)} ชิ้น (ทิ้งเศษลอย)")
    return trimesh.util.concatenate(keep)


def clean_mesh(mesh: trimesh.Trimesh, cut_floor: bool) -> trimesh.Trimesh:
    print(f"[2/3] ทำความสะอาด mesh: {len(mesh.faces):,} faces")
    mesh.merge_vertices()
    mesh.update_faces(mesh.nondegenerate_faces())
    mesh.remove_unreferenced_vertices()

    diag = float(np.linalg.norm(mesh.extents))
    floor_ok = False

    if cut_floor:
        v = mesh.vertices
        sample = v[np.random.default_rng(1).choice(len(v), min(len(v), 60000), replace=False)]
        thr = diag * 0.006
        n, d, ratio = ransac_plane(sample, thr)
        if n is not None and ratio > 0.08:
            dist = sample @ n + d
            far = np.abs(dist) > thr * 4
            # วัตถุอยู่ฝั่งที่มีจุดลอยห่างพื้นมากกว่า
            if (dist[far] < 0).sum() > (dist[far] > 0).sum():
                n, d = -n, -d
            R = trimesh.geometry.align_vectors(n, [0, 0, 1])
            mesh.apply_transform(R)
            # ย้ายให้พื้นอยู่ที่ z = 0
            p0 = -d * n
            z0 = (R[:3, :3] @ p0)[2]
            mesh.apply_translation([0, 0, -z0])
            print(f"      พบพื้นโต๊ะ ({ratio*100:.0f}% ของจุด) → ตัดออกและตั้งวัตถุให้ตรง")
            mesh = slice_up(mesh, thr * 2.5)
            floor_ok = True
        else:
            print("      ไม่พบระนาบพื้นที่ชัดเจน → ข้ามการตัดพื้น")

    mesh = keep_main_part(mesh)

    if not floor_ok:
        # ทำฐานเรียบ: ตัดส่วนล่างสุด 1% ของความสูง
        zmin, zmax = mesh.bounds[:, 2]
        mesh = slice_up(mesh, zmin + (zmax - zmin) * 0.01)
        mesh.apply_translation([0, 0, -mesh.bounds[0, 2]])
    return mesh


def slice_up(mesh: trimesh.Trimesh, z: float) -> trimesh.Trimesh:
    """เก็บเฉพาะส่วนเหนือระนาบ z และปิดหน้าตัดให้เป็นฐานเรียบ"""
    try:
        out = mesh.slice_plane([0, 0, z], [0, 0, 1], cap=True)
    except Exception:
        out = mesh.slice_plane([0, 0, z], [0, 0, 1], cap=False)
    if out is None or len(out.faces) == 0:
        return mesh
    return out


# ---------------------------------------------------------------- 3) Scale + export
def finalize(mesh, size_mm, height_mm, keep_scale, target_faces):
    ext = mesh.extents
    if not keep_scale:
        if height_mm:
            s = height_mm / ext[2]
        elif size_mm:
            s = size_mm / ext.max()
        else:
            s = 100.0 / ext.max()
            print("      ⚠ ไม่ได้ระบุขนาดจริง → ตั้งด้านยาวสุด = 100 mm (ใช้ --height-mm หรือ --size-mm)")
        mesh.apply_scale(s)

    # วางกึ่งกลางแท่นพิมพ์ ฐานที่ z = 0
    b = mesh.bounds
    mesh.apply_translation([-(b[0, 0] + b[1, 0]) / 2, -(b[0, 1] + b[1, 1]) / 2, -b[0, 2]])

    if target_faces and len(mesh.faces) > target_faces:
        try:
            mesh = mesh.simplify_quadric_decimation(face_count=target_faces)
            print(f"      ลดจำนวน faces เหลือ {len(mesh.faces):,}")
        except Exception as e:
            print(f"      (ข้ามการลด faces: {e} — ติดตั้ง pip install fast-simplification)")

    trimesh.repair.fill_holes(mesh)
    trimesh.repair.fix_normals(mesh)
    return mesh


def main():
    ap = argparse.ArgumentParser(description="ชุดภาพ Scan3D → STL สำหรับเครื่องพิมพ์ 3 มิติ")
    ap.add_argument("input", nargs="?", help="ไฟล์ ZIP หรือโฟลเดอร์ภาพจากแอป")
    ap.add_argument("--mesh", help="ข้าม photogrammetry ใช้ mesh ที่มีอยู่ (.ply/.obj/.glb/.stl)")
    ap.add_argument("-o", "--output", default="scan.stl")
    ap.add_argument("--height-mm", type=float, help="ความสูงจริงของวัตถุ (mm)")
    ap.add_argument("--size-mm", type=float, help="ด้านที่ยาวที่สุดของวัตถุ (mm)")
    ap.add_argument("--keep-scale", action="store_true", help="ไม่ปรับขนาด (mesh มีหน่วยจริงอยู่แล้ว)")
    ap.add_argument("--no-floor-cut", action="store_true", help="ไม่ต้องหา/ตัดพื้นโต๊ะ")
    ap.add_argument("--target-faces", type=int, default=400_000, help="จำนวน faces สูงสุด (0 = ไม่ลด)")
    ap.add_argument("--colmap", default="colmap", help="คำสั่งหรือที่อยู่ของ COLMAP")
    ap.add_argument("--quality", default="high", choices=["low", "medium", "high", "extreme"])
    ap.add_argument("--no-gpu", action="store_true")
    ap.add_argument("--workdir", help="โฟลเดอร์ทำงาน (ค่าเริ่มต้น: โฟลเดอร์ชั่วคราว)")
    a = ap.parse_args()

    if a.mesh:
        raw = Path(a.mesh)
    elif a.input:
        work = Path(a.workdir) if a.workdir else Path(tempfile.mkdtemp(prefix="scan3d_"))
        print(f"      โฟลเดอร์ทำงาน: {work}")
        imgs = collect_images(Path(a.input), work)
        raw = run_colmap(a.colmap, imgs, work, a.quality, not a.no_gpu)
    else:
        ap.error("ต้องระบุไฟล์ ZIP/โฟลเดอร์ภาพ หรือ --mesh")

    mesh = trimesh.load(raw, force="mesh")
    mesh = clean_mesh(mesh, cut_floor=not a.no_floor_cut)
    mesh = finalize(mesh, a.size_mm, a.height_mm, a.keep_scale, a.target_faces)

    mesh.export(a.output)
    x, y, z = mesh.extents
    print(f"[3/3] บันทึก {a.output}")
    print(f"      ขนาด {x:.1f} × {y:.1f} × {z:.1f} mm | {len(mesh.faces):,} faces | "
          f"{'ปิดสนิท (watertight) ✅' if mesh.is_watertight else 'ยังมีรูบางจุด — ให้ slicer ซ่อมอัตโนมัติ'}")


if __name__ == "__main__":
    main()
