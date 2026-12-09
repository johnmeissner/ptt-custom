"""Writes build/version_info.txt (Windows file properties) and mesh_ptt/_version.py."""
import os
import sys

v = sys.argv[1]  # e.g. 1.0.21
nums = [int(x) for x in v.split(".")] + [0] * 4
t = tuple(nums[:4])
os.makedirs("build", exist_ok=True)
with open("mesh_ptt/_version.py", "w") as f:
    f.write(f'__version__ = "{v}"\n')
with open("build/version_info.txt", "w") as f:
    f.write(f"""VSVersionInfo(
  ffi=FixedFileInfo(filevers={t}, prodvers={t}, mask=0x3f, flags=0x0, OS=0x40004, fileType=0x1, subtype=0x0),
  kids=[StringFileInfo([StringTable('040904B0', [
    StringStruct('CompanyName', 'Radiomesh'),
    StringStruct('FileDescription', 'Mesh PTT'),
    StringStruct('FileVersion', '{v}'),
    StringStruct('InternalName', 'Mesh PTT'),
    StringStruct('OriginalFilename', 'Mesh PTT.exe'),
    StringStruct('ProductName', 'Mesh PTT'),
    StringStruct('ProductVersion', '{v}')])]),
    VarFileInfo([VarStruct('Translation', [1033, 1200])])])
""")
print("version", v)
