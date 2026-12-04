/**
 * Google Apps Script Web App for YOLO AI Cam (5TB Google Drive Storage)
 *
 * Hướng dẫn Deploy (1 phút):
 * 1. Vào https://script.google.com -> "New project" (Dự án mới).
 * 2. Xóa hết code mặc định, dán toàn bộ file này vào và bấm Lưu (Ctrl+S).
 * 3. Bấm "Deploy" -> "New deployment" -> chọn loại "Web app":
 *    - Execute as: "Me" (Tài khoản Drive 5TB của bạn)
 *    - Who has access: "Anyone" (Bất kỳ ai)
 * 4. Cấp quyền truy cập Google Drive khi được hỏi -> Copy URL dạng:
 *    https://script.google.com/macros/s/AKfycb.../exec
 *    và gửi lại URL này để gắn cứng vào app Host.
 */

const ROOT_FOLDER_NAME = "YOLO_AI_Cam";

function getOrCreateFolder(parent, name) {
  const it = parent.getFoldersByName(name);
  if (it.hasNext()) return it.next();
  return parent.createFolder(name);
}

function getTodayFolder() {
  const root = getOrCreateFolder(DriveApp.getRootFolder(), ROOT_FOLDER_NAME);
  const now = new Date();
  const yyyy = now.getFullYear();
  const mm = String(now.getMonth() + 1).padStart(2, "0");
  const dd = String(now.getDate()).padStart(2, "0");
  return getOrCreateFolder(root, `${yyyy}-${mm}-${dd}`);
}

function jsonResponse(obj) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}

function doPost(e) {
  try {
    const raw = e && e.postData && e.postData.contents ? e.postData.contents : "";
    if (!raw) return jsonResponse({ ok: false, error: "Empty body" });

    const req = JSON.parse(raw);
    const filename = (req.filename || ("clip_" + Date.now() + ".mp4")).replace(/[^A-Za-z0-9_.-]/g, "_");
    const mimeType = req.mimeType || "video/mp4";
    const dataBase64 = req.dataBase64 || "";
    if (!dataBase64) return jsonResponse({ ok: false, error: "Missing dataBase64" });

    const bytes = Utilities.base64Decode(dataBase64);
    const blob = Utilities.newBlob(bytes, mimeType, filename);
    const folder = getTodayFolder();
    const file = folder.createFile(blob);
    file.setSharing(DriveApp.Access.ANYONE_WITH_LINK, DriveApp.Permission.VIEW);

    const fileId = file.getId();
    return jsonResponse({
      ok: true,
      id: fileId,
      name: file.getName(),
      sizeKb: Math.max(1, Math.round(file.getSize() / 1024)),
      url: "https://drive.google.com/uc?export=download&id=" + fileId
    });
  } catch (err) {
    return jsonResponse({ ok: false, error: String(err) });
  }
}

function doGet(e) {
  try {
    const rootIt = DriveApp.getRootFolder().getFoldersByName(ROOT_FOLDER_NAME);
    if (!rootIt.hasNext()) return jsonResponse({ videos: [] });
    const root = rootIt.next();

    const videos = [];
    const dayFolders = root.getFolders();
    const folderList = [];
    while (dayFolders.hasNext()) folderList.push(dayFolders.next());
    folderList.sort((a, b) => b.getName().localeCompare(a.getName()));

    for (let i = 0; i < folderList.length && videos.length < 30; i++) {
      const files = folderList[i].getFiles();
      while (files.hasNext() && videos.length < 30) {
        const f = files.next();
        if (!f.getName().endsWith(".mp4")) continue;
        videos.push({
          name: f.getName(),
          label: folderList[i].getName() + " • " + f.getName().replace("clip_", "").replace(".mp4", ""),
          sizeKb: Math.max(1, Math.round(f.getSize() / 1024)),
          url: "https://drive.google.com/uc?export=download&id=" + f.getId()
        });
      }
    }
    videos.sort((a, b) => b.name.localeCompare(a.name));
    return jsonResponse({ videos: videos });
  } catch (err) {
    return jsonResponse({ videos: [], error: String(err) });
  }
}
