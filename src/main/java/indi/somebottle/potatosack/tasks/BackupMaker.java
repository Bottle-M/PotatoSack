package indi.somebottle.potatosack.tasks;

import com.google.gson.Gson;
import indi.somebottle.potatosack.PotatoSack;
import indi.somebottle.potatosack.clients.base.Client;
import indi.somebottle.potatosack.clients.base.entities.FileItem;
import indi.somebottle.potatosack.tasks.entities.BackupRecord;
import indi.somebottle.potatosack.tasks.entities.WorldSaveState;
import indi.somebottle.potatosack.tasks.entities.ZipEntryInfo;
import indi.somebottle.potatosack.utils.*;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * backup.json 以及各备份路径的 _备份路径标识.bin 均放在插件目录 plugins/PotatoSack/data 下
 */
public class BackupMaker {
    private final Client client;
    private final Plugin plugin;
    // 记录等数据文件存放目录，plugins/PotatoSack/data
    private final String pluginDataPath;
    // 临时压缩包存放目录，plugins/PotatoSack/temp
    private final String pluginTempPath;
    private final Config config;
    private final Gson gson = new Gson();
    @SuppressWarnings("FieldCanBeLocal")
    private final String DIR_FILE_RECORDS_FILE_PREFIX = "_"; // 目录文件哈希记录文件名前缀
    /**
     * 拼入规范化文件名的路径哈希前缀长度（取 MD5 前 8 个十六进制字符），用于避免不同路径规范化后撞名
     * <p>
     * 比如 world/region 和 world__region 目录规范化后都是 world__region，如果加上哈希就不会重名了
     */
    private static final int PATH_HASH_PREFIX_LEN = 8;
    /**
     * 全量备份指数退避计算器 (秒)
     */
    private final ExponentialBackoffCalculator fullBackupBackoffCalculator;
    /**
     * 增量备份指数退避计算器 (秒)
     */
    private final ExponentialBackoffCalculator increBackupBackoffCalculator;

    /**
     * 构造 BackupMaker
     *
     * @param client 文件服务客户端对象
     * @param config 配置对象
     * @throws IOException IO 异常，通常是网络原因
     */
    @SuppressWarnings({"ResultOfMethodCallIgnored", "unchecked"})
    public BackupMaker(Client client, Config config) throws IOException {
        this.client = client;
        this.config = config;
        this.plugin = PotatoSack.getPluginInstance();
        pluginDataPath = plugin.getDataFolder() + File.separator + "data";
        pluginTempPath = plugin.getDataFolder() + File.separator + "temp";
        // 建立必要的目录
        File tempDir = new File(pluginTempPath);
        if (!tempDir.exists())
            tempDir.mkdirs();
        File dataDir = new File(pluginDataPath);
        if (!dataDir.exists())
            dataDir.mkdirs();
        // 初始化本地备份记录文件
        // 先检查 backup.json
        File backupRecordFile = getBackupRecordFile();
        ConsoleSender.toConsole("Reading backup record file: " + backupRecordFile.getAbsolutePath());
        if (getBackupRecord() == null) {
            // 这里拉取失败时 getBackupRecord 会自动建立新的 backup 记录文件，创建失败才会返回 null
            throw new IOException("Failed to create local backup record file.");
        }
        List<String> backupConfPaths = (List<String>) config.getConfig(Config.KEYS.PATHS);
        if (backupConfPaths == null || backupConfPaths.isEmpty()) {
            throw new IOException("No backup paths configured (paths: []). Please configure at least one directory path in configs.yml.");
        }
        // 先检查配置的备份路径是否都是真实的目录路径
        List<String> relativeBackupConfPaths = new ArrayList<>();
        for (String backupConfPath : backupConfPaths) {
            try {
                File backupConfFile = Utils.resolveBackupConfPath(backupConfPath);
                // 检查路径是否存在且是目录
                if (!backupConfFile.exists() || !backupConfFile.isDirectory()) {
                    throw new IOException("does not exist or is not a directory.");
                }
                // 如果不是服务端根目录的子孙路径就会抛出异常
                String relativePath = Utils.pathRelativeToServer(backupConfFile);
                if (relativePath.isEmpty()) {
                    // 不能是服务端根目录
                    throw new IOException("refers to the server root directory, which is not allowed.");
                }
                relativeBackupConfPaths.add(relativePath);
            } catch (Exception e) {
                throw new IOException("Backup path '" + backupConfPath + "' is invalid: " + e.getMessage(), e);
            }
        }
        // 接着检查路径是否有交叠（即是否存在某个路径是另一个路径的父目录或子目录），如果有交叠就抛出异常
        if (Utils.hasOverlappingRelativePaths(relativeBackupConfPaths)) {
            throw new IOException("There are overlapping backup paths in the configuration. Please make sure no backup path is a parent or child of another backup path.");
        }
        // 再检查配置的各个待备份路径的记录文件是否存在
        for (String backupConfPath : backupConfPaths) {
            // 每个待备份路径都有一个目录下文件的哈希记录文件 _备份路径标识.bin，存放上一次备份时该路径下所有文件的哈希值
            File dirFileRecordsFile = getDirFileRecordsFile(backupConfPath);
            ConsoleSender.toConsole("Reading hash record file: " + dirFileRecordsFile.getAbsolutePath());
            if (getDirFileRecords(backupConfPath) == null) {
                // 这里拉取失败时 getDirFileRecords 会自动建立新的记录文件，创建失败才会返回 null
                throw new IOException("Failed to create local record file for backup path: " + backupConfPath);
            }
        }
        // 初始化指数退避计算器
        fullBackupBackoffCalculator = new ExponentialBackoffCalculator(300);
        increBackupBackoffCalculator = new ExponentialBackoffCalculator(300);
    }

    /**
     * 请理临时目录中的文件，临时目录只有一层
     */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public void cleanTempDir() {
        File tempDir = new File(pluginTempPath);
        if (tempDir.exists()) {
            File[] files = tempDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    file.delete();
                }
            }
        }
    }

    /**
     * 把配置的备份路径转换为相对服务端根目录的相对路径，然后转换为可用于文件名的规范化字符串。
     * <p>
     * 为避免不同路径归一化后撞名（如 "a/b" 与 "a__b" 都得到 "a__b"），
     * 在末尾拼入"去空格后的原路径"MD5 哈希的前若干位。
     * </p>
     *
     * <p><b>如果就是服务端根目录，会返回 "__root_" + 哈希前缀</b></p>
     *
     * @param backupConfPath 配置的备份路径字符串
     * @return 规范化的路径字符串，例如 world -> world_[hash], world/region -> world__region_[hash]
     */
    private String backupConfPathToNormalizedName(String backupConfPath) throws IOException {
        // 先转换为相对于服务端根目录的相对路径
        String relativePath = Utils.pathRelativeToServer(new File(backupConfPath));
        // 先把反斜杠替换成斜杠，再把多个连续的斜杠替换成一个斜杠
        // 然后去掉前导、后缀斜杠
        String normalizedPath = relativePath.replace('\\', '/').replaceAll("/+", "/").replaceAll("^/+", "").replaceAll("/+$", "");
        // 对去空格后的原路径计算哈希，取前若干位拼入文件名，避免不同路径归一化后撞名
        String pathHashPrefix = Utils.md5Hex(normalizedPath.replace(" ", "")).substring(0, PATH_HASH_PREFIX_LEN);
        if (normalizedPath.isBlank()) {
            return "__root_" + pathHashPrefix;
        }
        // 再把斜杠替换成双下划线，并把其他不合法的字符替换成下划线，得到最终的规范化字符串
        return normalizedPath.replace("/", "__").replaceAll("[^\\p{L}\\p{N}._-]", "_") + "_" + pathHashPrefix;
    }

    /**
     * 根据规范的备份标识名构建对应的目录文件哈希记录文件名，文件名为 _备份路径标识.bin
     *
     * @param normalizedFileName 规范的备份标识名字符串，通过 backupConfPathToNormalizedName 方法获得
     * @return 记录文件名字符串，带 .bin 后缀
     */
    private String buildDirFileRecordsFilename(String normalizedFileName) {
        return DIR_FILE_RECORDS_FILE_PREFIX + normalizedFileName + ".bin";
    }

    /**
     * 写入本地的 backup.json
     *
     * @param rec 备份记录 BackupRecord 对象
     * @throws IOException IO异常
     */
    public void writeBackupRecord(BackupRecord rec) throws IOException {
        rec.setFileUpdateTime(Utils.timestamp());
        Files.write(getBackupRecordFile().toPath(), gson.toJson(rec).getBytes());
    }

    /**
     * writeBackupRecord 的重载，写入本地的 backup.json
     *
     * @param lastFullBackupTime  最近一次全量备份时间戳
     * @param lastIncreBackupTime 最近一次增量备份时间戳
     * @param lastFullBackupId    最近一次备份组号
     * @param lastIncreBackupId   最近一次增量备份 ID
     * @param increBackupsHistory 增量备份的历史时间戳信息
     * @throws IOException IO异常
     */
    public void writeBackupRecord(long lastFullBackupTime, long lastIncreBackupTime, String lastFullBackupId, String lastIncreBackupId, List<BackupRecord.IncreBackupHistoryItem> increBackupsHistory) throws IOException {
        BackupRecord rec = new BackupRecord();
        rec.setLastFullBackupTime(lastFullBackupTime);
        rec.setLastIncreBackupTime(lastIncreBackupTime);
        rec.setFileUpdateTime(Utils.timestamp());
        rec.setLastFullBackupId(lastFullBackupId);
        rec.setLastIncreBackupId(lastIncreBackupId);
        rec.setIncreBackupsHistory(increBackupsHistory);
        writeBackupRecord(rec);
    }

    /**
     * 将下次全量备份延迟至当前时间的一段时间后（指数退避，退避时间上界为直至下一次备份启动的间隔时间）
     *
     * @param rec BackupRecord 备份记录文件对象
     * @throws IOException 文件读写异常
     */
    public void putOffFullBackup(BackupRecord rec) throws IOException {
        String fullBackupCronExp = (String) config.getConfig(Config.KEYS.CRON.FULL_BACKUP);
        CronUtils fullBackupCron = new CronUtils(fullBackupCronExp);
        long nextTimestampFromNow = fullBackupCron.nextExecutionTimestamp(Utils.timestamp());
        // 计算现在到下一次执行的时间间隔
        long durationToNext = (nextTimestampFromNow - Utils.timestamp());
        // 计算自上次执行至今的时间间隔
        long durationFromLast = fullBackupCron.timeFromLastExecution(Utils.timestamp());
        // 退避时间不可超过 <自上一次执行到下一次执行的时间间隔>
        long durationFromLastToNext = durationToNext + durationFromLast;
        long backoffSec = fullBackupBackoffCalculator.getNextBackoffTime(durationFromLastToNext);
        fullBackupBackoffCalculator.backoff();
        rec.setLastFullBackupTime(Utils.timestamp() - durationFromLast + backoffSec);
        // 更新 backup.json
        writeBackupRecord(rec);
    }

    /**
     * 将下次增量备份延迟到当前时间的一段时间后（指数退避）
     *
     * @param rec BackupRecord 备份记录文件对象
     * @throws IOException 文件读写异常
     */
    public void putOffIncreBackup(BackupRecord rec) throws IOException {
        String increBackupCronExp = (String) config.getConfig(Config.KEYS.CRON.INCREMENTAL_BACKUP);
        CronUtils increBackupCron = new CronUtils(increBackupCronExp);
        long nextTimestampFromNow = increBackupCron.nextExecutionTimestamp(Utils.timestamp());
        // 计算现在到下一次执行的时间间隔
        long durationToNext = (nextTimestampFromNow - Utils.timestamp());
        // 计算自上次执行至今的时间间隔
        long durationFromLast = increBackupCron.timeFromLastExecution(Utils.timestamp());
        // 退避时间不可超过 <自上一次执行到下一次执行的时间间隔>
        long durationFromLastToNext = durationToNext + durationFromLast;
        long backoffSec = increBackupBackoffCalculator.getNextBackoffTime(durationFromLastToNext);
        increBackupBackoffCalculator.backoff();
        rec.setLastIncreBackupTime(Utils.timestamp() - durationFromLast + backoffSec);
        // 更新 backup.json
        writeBackupRecord(rec);
    }

    /**
     * 写入本地的 _备份路径标识.bin
     *
     * @param backupConfPath 配置的备份路径字符串
     * @param entries        该备份路径下所有文件的记录条目（键为相对服务端根目录的路径）
     * @throws IOException IO异常
     */
    public void writeDirFileRecords(String backupConfPath, Map<String, DirFileRecord.FileEntry> entries) throws IOException {
        DirFileRecord rec = new DirFileRecord(getDirFileRecordsFile(backupConfPath));
        for (DirFileRecord.FileEntry entry : entries.values())
            rec.putEntry(entry);
        // fileUpdateTime 由 save() 自己刷新
        rec.save();
    }

    /**
     * ZIP 已经上传后，上传本次备份对应的记录，包括 backup.json 和各个备份路径下的记录。
     * 确保每份记录文件上传成功后，替换本地的
     *
     * @param rec backup.json 备份记录对象
     * @param pathsToFileEntries 【备份路径 -> 待写入 .bin 中的文件条目集合】的映射
     * @param groupId 备份组 ID
     * @return 备份记录是否上传成果
     * @throws IOException IO 异常时抛出
     */
    private boolean publishBackupRecords(BackupRecord rec,
                                         Map<String, Collection<DirFileRecord.FileEntry>> pathsToFileEntries,
                                         String groupId) throws IOException {
        Path dataDir = getBackupRecordFile().toPath().getParent();
        // backup.json 的临时文件 backup-xxx.pending
        Path tmpBackupJsonPath = Files.createTempFile(dataDir, "backup-", ".pending");
        try {
            rec.setFileUpdateTime(Utils.timestamp());
            // 备份记录写入 backup-xxx.pending
            Files.writeString(tmpBackupJsonPath, gson.toJson(rec), StandardCharsets.UTF_8);
            String groupPath = Constants.APP_DATA_FOLDER + "/" + groupId + "/";
            // 上传 backup.json
            if (!client.uploadFile(tmpBackupJsonPath.toString(), groupPath + "backup.json"))
                return false;
            // 上传后原子替换本地 backup.json
            Utils.moveRecordFile(tmpBackupJsonPath, getBackupRecordFile().toPath());

            // 每份目录记录只暂存到自身上传完成，不提前覆盖本地旧记录。
            for (Map.Entry<String, Collection<DirFileRecord.FileEntry>> kv : pathsToFileEntries.entrySet()) {
                // 根据备份路径生成备份路径标识，形成 _备份路径标识.bin
                Path destPath = getDirFileRecordsFile(kv.getKey()).toPath();
                // 创建临时记录文件 record-xxx.pending
                Path tmpRecordBinPath = Files.createTempFile(dataDir, "record-", ".pending");
                try {
                    DirFileRecord snapshot = new DirFileRecord(tmpRecordBinPath.toFile());
                    for (DirFileRecord.FileEntry item : kv.getValue())
                        snapshot.putEntry(item);
                    snapshot.save();
                    // 同样是先上传再原子移动
                    if (!client.uploadFile(tmpRecordBinPath.toString(), groupPath + destPath.getFileName()))
                        return false;
                    Utils.moveRecordFile(tmpRecordBinPath, destPath);
                } finally {
                    Files.deleteIfExists(tmpRecordBinPath);
                    Files.deleteIfExists(tmpRecordBinPath.resolveSibling(tmpRecordBinPath.getFileName() + ".tmp"));
                }
            }
            return true;
        } finally {
            Files.deleteIfExists(tmpBackupJsonPath);
        }
    }

    /**
     * 取得本地的 backup.json 对象
     *
     * @return BackupRecord对象
     * @apiNote 如果 backup.json 不存在本地，会从云端拉取，拉取不成功会自动建立新的 backup.json，创建失败会返回 null
     */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public BackupRecord getBackupRecord() throws IOException {
        File backupRecordFile = getBackupRecordFile();
        if (!backupRecordFile.exists()) {
            if (!pullRecordsFile("backup.json")) {
                ConsoleSender.logInfo("Local backup record file not found, and failed to pull from cloud. Creating new local backup record file...");
                if (!backupRecordFile.getParentFile().exists()) // 要先把必要的目录给建立了
                    backupRecordFile.getParentFile().mkdirs();
                if (backupRecordFile.createNewFile()) {
                    // 初始化文件JSON内容
                    writeBackupRecord(0, 0, "", "", new ArrayList<>());
                } else {
                    return null; // 获取失败
                }
            }
        }
        // 读入backup.json
        String backupJson = new String(Files.readAllBytes(backupRecordFile.toPath()));
        // 解析成配置对象
        return gson.fromJson(backupJson, BackupRecord.class);
    }

    /**
     * 获得备份路径对应的备份记录（_备份路径标识.bin）
     *
     * @param backupConfPath 配置的备份路径字符串
     * @return 已经 load() 过的 DirFileRecord；连文件都没法新建时返回 null
     * @throws IOException IO异常
     * @apiNote 如果本地不存在，会从云端拉取；拉取不成功会自动建立一个新的空记录。
     */
    @SuppressWarnings("ResultOfMethodCallIgnored")
    public DirFileRecord getDirFileRecords(String backupConfPath) throws IOException {
        File dirFileRecordsFile = getDirFileRecordsFile(backupConfPath);
        if (!dirFileRecordsFile.exists()) {
            // 如果本地没有则尝试从云端拉取
            if (!pullRecordsFile(buildDirFileRecordsFilename(backupConfPathToNormalizedName(backupConfPath)))) {
                ConsoleSender.logInfo("Local record file for directory " + backupConfPath + " not found, and failed to pull from cloud. Creating new local record file...");
                // 如果云端也没有则创建新文件
                if (!dirFileRecordsFile.getParentFile().exists()) // 要先把必要的目录给建立了
                    dirFileRecordsFile.getParentFile().mkdirs();
                // 在本地新建一个空记录并落盘
                new DirFileRecord(dirFileRecordsFile).save();
                if (!dirFileRecordsFile.exists()) {
                    // 若文件都没法新建，返回 null
                    return null;
                }
            }
        }
        DirFileRecord rec = new DirFileRecord(dirFileRecordsFile);
        rec.load();
        return rec;
    }

    /**
     * 获得本地的backup.json文件对象
     *
     * @return File对象
     */
    public File getBackupRecordFile() {
        return new File(pluginDataPath + File.separator + "backup.json");
    }

    /**
     * 根据配置的备份路径字符串获取 _备份路径标识.bin 的文件（哈希）记录文件 File 对象
     *
     * @param backupConfPath 配置的备份路径字符串
     * @return File 对象
     * @apiNote _备份路径标识.bin 中存放配置的目录中所有文件的最后哈希值
     */
    public File getDirFileRecordsFile(String backupConfPath) throws IOException {
        String normalizedPathName = backupConfPathToNormalizedName(backupConfPath);
        return new File(pluginDataPath + File.separator + buildDirFileRecordsFilename(normalizedPathName));
    }

    /**
     * 从云端拉取数据目录中的记录文件 PotatoSack/备份组号/[fileName]
     *
     * @param fileName 文件名（含后缀）
     * @return 是否拉取成功
     * @throws IOException 发生网络问题(比如timeout)时会抛出此错误
     * @apiNote 文件名需要带后缀，比如 backup.json 或 _备份路径标识.bin
     */
    public boolean pullRecordsFile(String fileName) throws IOException {
        return pullRecordsFile(new String[]{fileName});
    }

    /**
     * 从云端拉取最新一组备份中的记录文件 PotatoSack/备份组号/*
     *
     * @param fileNames 文件名数组String[]，指定要下载的一组记录文件
     * @return 是否拉取成功
     * @throws IOException 发生网络问题(比如timeout)时会抛出此错误
     * @apiNote 文件名需要带后缀，比如 backup.json 或 _备份路径标识.bin
     */
    @SuppressWarnings("StringEqualsEmptyString")
    public boolean pullRecordsFile(String[] fileNames) throws IOException {
        // 先对OneDrive下的插件数据目录进行列表
        List<FileItem> itemsRes = client.listItems(Constants.APP_DATA_FOLDER);
        List<String> folderNames = new ArrayList<>();
        for (FileItem item : itemsRes) {
            if (item.isFolder())
                folderNames.add(item.getName());
        }
        folderNames.sort(Comparator.reverseOrder());
        // 找出字典序上最大的、且其中有 backup.json 的子目录，这里的目录名格式形如 020240104000001
        String latestFolderName = "";
        for (String folderName : folderNames) {
            FileItem backupJson = client.getItem(
                    Constants.APP_DATA_FOLDER + "/" + folderName + "/backup.json");
            if (backupJson != null && !backupJson.isFolder()) {
                latestFolderName = folderName;
                break;
            }
        }

        if (latestFolderName.equals(""))
            return false;

        // 从云端拉取记录文件
        boolean success = true;
        for (String name : fileNames) {
            String recordFilePath = pluginDataPath + File.separator + name;
            boolean downloaded = client.downloadFile(
                    Constants.APP_DATA_FOLDER + "/" + latestFolderName + "/" + name,
                    recordFilePath);
            if (!downloaded && name.equals("backup.json"))
                throw new IOException(
                        "Failed to download backup.json from completed group " + latestFolderName);
            success = downloaded && success;
        }
        return success;
    }

    /**
     * 获取当前的全量备份组号
     *
     * @param rec 备份记录对象
     * @return 下一个全量备份组号
     */
    private static @NotNull String getNextFullBackupId(BackupRecord rec) {
        String currFullBackupId; // 备份组号
        String currDate = Utils.getDateStr(); // 当前日期，形如 20240104
        String lastFullBackupId = rec.getLastFullBackupId(); // 获得前一次的备份组号
        if (lastFullBackupId.equals("") || !lastFullBackupId.substring(1, 9).equals(currDate)) {
            // 1. 尚无备份组 或 2. 不是同一天，从序号 1 重新开始
            currFullBackupId = "0" + currDate + "000001";
        } else {
            // 否则直接递增序号即可
            int serialNum = Integer.parseInt(lastFullBackupId.substring(9)) + 1;
            currFullBackupId = "0" + currDate + String.format("%06d", serialNum);
        }
        return currFullBackupId;
    }

    /**
     * 建立一个全量备份
     *
     * @return 是否成功
     * @throws IOException          IO 异常
     * @throws InterruptedException 中断异常
     * @throws NullPointerException 空指针异常（按理来说不应该出现，和记录文件读取有关）
     * @apiNote 本方法会进行: <p>1. 压缩相应文件</p><p>2. 上传压缩后的文件</p><p>3. 检查是否有需要删除的备份组（只保留几组）</p>
     */
    @SuppressWarnings({"unchecked"})
    public boolean makeFullBackup() throws IOException, InterruptedException, NullPointerException {
        ConsoleSender.toConsole("Making full backup...");
        // 获得备份记录文件
        BackupRecord rec = getBackupRecord();
        // 获得配置的备份路径列表
        List<String> backupConfPaths = (List<String>) config.getConfig(Config.KEYS.PATHS);
        // 加载 .potatosackignore（若存在）；解析失败则本次备份失败（严格）
        IgnoreMatcher ignorer = IgnoreMatcher.loadDefault();
        // 1. 扫描各备份目录: 一遍遍历同时得到「_备份路径标识.bin 的内容」和「本次要打包的条目」
        long scanStartTime = System.currentTimeMillis();
        List<ZipEntryInfo> backupEntries = new ArrayList<>();
        // 暂存各备份路径的新记录，待上传成功后再写入硬盘。
        // 若在扫描时就写入，一旦后续压缩/上传失败或进程退出，本地记录已经前移，而对应的全量备份并不存在，
        // 那些未再变化的文件会被判为"已备份"而漏掉
        Map<String, Collection<DirFileRecord.FileEntry>> pathsToFileEntries = new LinkedHashMap<>();
        for (String backupConfPath : backupConfPaths) {
            // 全量备份: 旧记录传空 Map，于是所有文件都被当作"新文件"，全部打包。
            // 这也意味着全量备份会把整个世界重新哈希一遍、重建记录，是 mtime 快路径的逃生口
            ScanUtils.ScanResult scan = ScanUtils.scanBackupPath(
                    Utils.resolveBackupConfPath(backupConfPath), new HashMap<>(), ignorer);
            backupEntries.addAll(scan.changed);
            // _备份路径标识.bin 中存放该备份路径下所有文件的哈希、最后修改时间，以及 .mca 的区块时间戳
            pathsToFileEntries.put(backupConfPath, scan.entries.values());
        }
        // 统计扫描和计算哈希所需的时间 T
        long scanDuration = (System.currentTimeMillis() - scanStartTime) / 1000;
        String currFullBackupId = getNextFullBackupId(rec);
        // 全量备份文件在云端的路径
        String remotePath = Constants.APP_DATA_FOLDER + "/" + currFullBackupId + "/full.zip";
        ZipEntryInfo[] backupZipEntryInfos = backupEntries.toArray(new ZipEntryInfo[0]);
        if ((boolean) config.getConfig(Config.KEYS.USE_STREAMING_COMPRESSION_UPLOAD)) {
            // ################### 采用压缩时上传方式（内存中操作，节省硬盘空间）
            ConsoleSender.toConsole("------>[ Using Streaming Compression Upload ]<------");
            // 这里需要临时禁止自动保存
            // 因为这种上传方式需要先计算一遍ZipOutputStream输出的文件大小，再上传
            // 要保证这个期间世界数据不会变动，否则会上传失败
            // 储存停止自动保存的世界：只暂停世界目录与备份路径有交叠、且未被整体忽略的世界；若某世界目录无法解析则保守关闭全部
            List<String> worldsToPause = Utils.getWorldNamesOverlappingBackupPaths(backupConfPaths, ignorer);
            List<WorldSaveState> worldSaveStates = Utils.disableWorldsSave(plugin, worldsToPause);
            ConsoleSender.toConsole("Temporarily disabled world auto-save...");
            try {
                // 等待残余的异步保存完成
                try {
                    waitForAsyncSavesComplete(backupConfPaths, ignorer, scanDuration);
                } catch (IOException e) {
                    // 等待异步保存完成时出现 IO 异常，按失败处理并指数退避
                    ConsoleSender.logError("Failed to wait for async saves to complete: " + e.getMessage());
                    putOffFullBackup(rec);
                    return false;
                }
                if (!client.streamCompressAndUpload(backupZipEntryInfos, remotePath, true)) {
                    // 如果流式压缩上传失败了就指数退避
                    putOffFullBackup(rec);
                    return false;
                }
            } finally {
                // 恢复世界自动保存
                Utils.enableWorldsSave(plugin, worldSaveStates);
                ConsoleSender.toConsole("Enabled world auto-save...");
            }
        } else {
            // ################### 采用先把压缩后的zip文件全写入硬盘，再把硬盘中的文件上传的方式
            ConsoleSender.toConsole("------>[ Using Traditional Upload (Fully write zip file to local temp folder first) ]<------");
            ConsoleSender.toConsole("Compressing...");
            // 临时文件路径
            String tempOutputFilePath = pluginTempPath + File.separator + "full" + Utils.timestamp() + ".zip";
            // 2. 开始压缩
            if (!Utils.zipSpecificFiles(backupZipEntryInfos, tempOutputFilePath, true))
                return false;
            // 3. 上传压缩好的文件
            ConsoleSender.toConsole("Uploading Full Backup...");
            if (!client.uploadLargeFile(tempOutputFilePath, remotePath)) {
                putOffFullBackup(rec);
                return false;
            }
        }
        // 4. 准备新备份记录，写入 backup.json
        rec.setLastFullBackupId(currFullBackupId);
        rec.setLastFullBackupTime(Utils.timestamp());
        // 全量备份后也要修改增量备份时间记录
        rec.setLastIncreBackupTime(Utils.timestamp());
        rec.setLastIncreBackupId(""); // 同时重置增量备份ID，让其从000001重新开始
        // 全量备份后重置增量备份历史
        rec.clearIncreBackupsHistory();
        ConsoleSender.toConsole("Uploading Record Files...");
        if (!publishBackupRecords(rec, pathsToFileEntries, currFullBackupId))
            return false;
        // 如果备份成功了就重置指数退避计算器
        fullBackupBackoffCalculator.reset();
        // 全量备份完成，根据在线人数决定是否重置标记位
        try {
            if (Bukkit.getOnlinePlayers().size() < 1) {
                // 无人在线，重置标记位
                LocalStatus.getInstance().setFullBackupFlag(false);
                // 同时全量备份优于增量备份，因此也要重置增量备份标记位
                LocalStatus.getInstance().setIncreBackupFlag(false);
            }
            // 如果有人在线，保持 true
        } catch (IOException e) {
            ConsoleSender.logError("[LocalStatus] Failed to reset full backup flag: " + e.getMessage());
            e.printStackTrace();
        }
        // 5. 删除过时备份
        // 列出云端目录中所有目录
        List<FileItem> itemsRes = client.listItems(Constants.APP_DATA_FOLDER);
        // 筛出目录
        // 按字典升序排序，把老备份放在前面
        List<FileItem> folderItems = itemsRes.stream()
                .filter(FileItem::isFolder)
                .sorted(Comparator.comparing(FileItem::getName))
                .toList();
        int deleteCnt = folderItems.size() - (int) config.getConfig(Config.KEYS.MAX_FULL_BACKUPS_RETAINED);
        if (deleteCnt > 0) {
            ConsoleSender.toConsole("Deleting Old Backups...");
            for (int i = 0; i < deleteCnt; i++) {
                // 移除多余备份
                String deleteName = folderItems.get(i).getName();
                if (!client.deleteItem(Constants.APP_DATA_FOLDER + "/" + deleteName))
                    return false;
            }
        }
        ConsoleSender.toConsole("Successfully made backup: " + currFullBackupId);
        return true;
    }

    /**
     * 建立一个增量备份
     *
     * @return 是否成功
     * @throws IOException          IO 异常
     * @throws InterruptedException 中断异常
     * @throws NullPointerException 空指针异常（按理来说不应该出现，和记录文件读取有关）
     */
    @SuppressWarnings({"StringEqualsEmptyString", "unchecked"})
    public boolean makeIncreBackup() throws IOException, InterruptedException, NullPointerException {
        ConsoleSender.toConsole("Making incremental backup...");
        // 获得备份记录文件
        BackupRecord rec = getBackupRecord();
        String lastFullBackupId = rec.getLastFullBackupId();
        if (lastFullBackupId.equals("")) {
            // 如果还没有全量备份则进行全量备份
            ConsoleSender.logWarn("No full backup found, trying to make full backup first.");
            return makeFullBackup();
        }
        // 获得配置的备份路径列表
        List<String> backupConfPaths = (List<String>) config.getConfig(Config.KEYS.PATHS);
        // 加载 .potatosackignore（若存在）；解析失败则本次备份失败（严格）
        IgnoreMatcher ignorer = IgnoreMatcher.loadDefault();
        // 记录相比上次增量备份时，被删除的文件的路径（相对路径）
        List<String> deletedPaths = new ArrayList<>();
        // 所有有变动的文件（文件绝对路径 + 包内相对路径；有基线的 .mca 还会带上区块时间戳）
        List<ZipEntryInfo> increEntryInfos = new ArrayList<>();
        // 暂存各备份路径的新记录，待上传成功后再写入硬盘（避免上传失败/中断时覆盖旧记录，导致下次增量漏掉本次未上传的变更）
        Map<String, Collection<DirFileRecord.FileEntry>> pathsToFileEntries = new LinkedHashMap<>();
        // 1. 扫描每个备份目录，比对旧记录找到有差异的文件
        long scanStartTime = System.currentTimeMillis();
        for (String backupConfPath : backupConfPaths) {
            // 获得上一次备份时该路径的记录
            DirFileRecord prevRec = getDirFileRecords(backupConfPath);
            // 一遍遍历同时完成: 按 mtime/哈希剪枝、找出变动的文件、给变动的 .mca 挂上旧记录的区块时间戳。
            // scanBackupPath 内部会先把旧记录里"现已忽略"的条目过滤掉，这里不用自己处理
            ScanUtils.ScanResult scan = ScanUtils.scanBackupPath(
                    Utils.resolveBackupConfPath(backupConfPath), prevRec.getEntries(), ignorer);
            increEntryInfos.addAll(scan.changed);
            deletedPaths.addAll(scan.deleted);
            // 暂存新记录，待上传成功后再写入硬盘
            pathsToFileEntries.put(backupConfPath, scan.entries.values());
        }
        long scanDuration = (System.currentTimeMillis() - scanStartTime) / 1000;
        // 若没有文件变更则不进行本次增量备份
        if (increEntryInfos.isEmpty() && deletedPaths.isEmpty()) {
            ConsoleSender.toConsole("No new files found, skip this incremental backup.");
            skipIncreBackup(); // 跳过本次增量备份
            return true;
        }
        // 2. 压缩
        // 写入deleted.files文件
        String deletedRecordPath = pluginTempPath + File.separator + "deleted.files";
        String deletedFileContent = String.join("\n", deletedPaths) + "\n";
        Files.write(new File(deletedRecordPath).toPath(), deletedFileContent.getBytes());
        // 把deleted.files文件也加入压缩包
        increEntryInfos.add(new ZipEntryInfo(deletedRecordPath, "deleted.files"));
        // 增量备份序号
        String increBackupId = rec.getLastIncreBackupId();
        if (increBackupId.equals("")) {
            // 若还没有序号记载则从1开始
            increBackupId = "000001";
        } else {
            // 否则在上一次的基础上递增
            long increBackupIdNum = Long.parseLong(increBackupId);
            increBackupId = String.format("%06d", increBackupIdNum + 1);
        }
        // 压缩包在云端的路径
        String remotePath = Constants.APP_DATA_FOLDER + "/" + lastFullBackupId + "/incre" + increBackupId + ".zip";
        if ((boolean) config.getConfig(Config.KEYS.USE_STREAMING_COMPRESSION_UPLOAD)) {
            // ################### 采用压缩时上传方式（内存中操作，节省硬盘空间）
            ConsoleSender.toConsole("------>[ Using Streaming Upload ]<------");
            // 这里需要临时禁止自动保存
            // 因为这种上传方式需要先计算一遍ZipOutputStream输出的文件大小，再上传
            // 要保证这个期间世界数据不会变动，否则会上传失败
            // 储存停止自动保存的世界：只暂停世界目录与备份路径有交叠、且未被整体忽略的世界；若某世界目录无法解析则保守关闭全部
            List<String> worldsToPause = Utils.getWorldNamesOverlappingBackupPaths(backupConfPaths, ignorer);
            List<WorldSaveState> worldSaveStates = Utils.disableWorldsSave(plugin, worldsToPause);
            ConsoleSender.toConsole("Temporarily stopped world auto-save...");
            try {
                // 等待残余的异步保存完成
                try {
                    waitForAsyncSavesComplete(backupConfPaths, ignorer, scanDuration);
                } catch (IOException e) {
                    // 等待异步保存完成时出现 IO 异常，按失败处理并指数退避
                    ConsoleSender.logError("Failed to wait for async saves to complete: " + e.getMessage());
                    putOffIncreBackup(rec);
                    return false;
                }
                if (!client.streamCompressAndUpload(increEntryInfos.toArray(new ZipEntryInfo[0]), remotePath, true)) {
                    // 流式压缩上传如果失败就指数退避
                    putOffIncreBackup(rec);
                    return false;
                }
            } finally {
                // 恢复世界自动保存
                Utils.enableWorldsSave(plugin, worldSaveStates);
                ConsoleSender.toConsole("Restarted world auto-save...");
            }
        } else {
            // ################### 采用先把压缩后的zip文件全写入硬盘，再把硬盘中的文件上传的方式
            ConsoleSender.toConsole("------>[ Using Traditional Upload (Fully write zip file to local temp folder first) ]<------");
            ConsoleSender.toConsole("Compressing...");
            // 输出文件路径
            String tempOutputFilePath = pluginTempPath + File.separator + "incre" + increBackupId + ".zip";
            // 执行压缩
            if (!Utils.zipSpecificFiles(increEntryInfos.toArray(new ZipEntryInfo[0]), tempOutputFilePath, true))
                return false;
            // 3. 上传
            ConsoleSender.toConsole("Uploading Incremental Backup...");
            if (!client.uploadFile(tempOutputFilePath, remotePath)) {
                putOffIncreBackup(rec);
                return false;
            }
        }
        // 4. 准备并发布新的增量记录
        rec.setLastIncreBackupId(increBackupId);
        long currentTimestamp = Utils.timestamp();
        rec.setLastIncreBackupTime(currentTimestamp);
        // 把增量备份记录加入历史
        rec.addIncreBackupHistoryItem(increBackupId, currentTimestamp);
        ConsoleSender.toConsole("Uploading Record Files...");
        if (!publishBackupRecords(rec, pathsToFileEntries, lastFullBackupId))
            return false;
        // 如果成功了就重置指数退避计算器
        increBackupBackoffCalculator.reset();
        // 增量备份完成，根据在线人数决定是否重置标记位
        try {
            if (Bukkit.getOnlinePlayers().size() < 1) {
                // 无人在线，重置标记位
                LocalStatus.getInstance().setIncreBackupFlag(false);
            }
            // 如果有人在线，保持 true
        } catch (IOException e) {
            ConsoleSender.logError("[LocalStatus] Failed to reset incremental backup flag: " + e.getMessage());
            e.printStackTrace();
        }
        ConsoleSender.toConsole("Successfully made incremental backup: " + increBackupId + " in backup group " + lastFullBackupId);
        return true;
    }

    /**
     * 获取上次全量备份时间戳
     *
     * @return 时间戳，单位秒
     * @throws IOException IO 异常
     */
    public long getLastFullBackupTime() throws IOException {
        BackupRecord rec = getBackupRecord();
        return rec.getLastFullBackupTime();
    }

    /**
     * 跳过本次全量备份，将 lastFullBackupTime 推进到当前时间。
     * <ul>
     *     <li>主要针对启用了 stop-full-backup-when-no-player 的情况</li>
     * </ul>
     * <p>
     * 避免下次检查时因 lastFullBackupTime 停留在过去而立即触发备份。
     * 这样就算玩家突然上线，备份也会等到下一个自然 cron 调度点才执行。
     *
     * @throws IOException IO 异常
     */
    public void skipFullBackup() throws IOException {
        BackupRecord rec = getBackupRecord();
        rec.setLastFullBackupTime(Utils.timestamp());
        writeBackupRecord(rec);
    }

    /**
     * 获取上次增量备份时间戳
     *
     * @return 时间戳，单位秒
     * @throws IOException IO 异常
     */
    public long getLastIncreBackupTime() throws IOException {
        BackupRecord rec = getBackupRecord();
        return rec.getLastIncreBackupTime();
    }

    /**
     * 跳过本次增量备份，将 lastIncreBackupTime 推进到当前时间。
     * <ul>
     *     <li>主要针对启用了 stop-full-backup-when-no-player 的情况</li>
     * </ul>
     * <p>
     * 避免下次检查时因 lastIncreBackupTime 停留在过去而立即触发备份。
     * 这样就算玩家突然上线，备份也会等到下一个自然 cron 调度点才执行。
     *
     * @throws IOException IO 异常
     */
    public void skipIncreBackup() throws IOException {
        BackupRecord rec = getBackupRecord();
        rec.setLastIncreBackupTime(Utils.timestamp());
        writeBackupRecord(rec);
    }

    /**
     * 在流式备份前等待残余的异步保存完成
     * <p>
     * 即使关闭了自动保存，之前可能还有正在异步进行的保存工作。
     * 此方法通过动态等待和文件变动检测，确保所有异步保存完成后再开始备份，
     * 避免因文件变动导致流式上传失败。
     * <p>
     * 等待策略：先等待 max(MIN_WAIT, scanDuration*2) 秒，然后检测文件是否变动，
     * 若有变动则继续等待，直到无变动或达到总等待上限。
     *
     * @param backupConfPaths 配置的备份路径列表，用于检测这些路径下的文件变动
     * @param ignorer         用于跳过被忽略的文件/目录（不等待其变动）
     * @param scanDuration    扫描文件哈希所用时长（秒）
     * @throws InterruptedException 线程中断异常
     */
    @SuppressWarnings("BusyWait")
    private void waitForAsyncSavesComplete(List<String> backupConfPaths, IgnoreMatcher ignorer, long scanDuration) throws InterruptedException, IOException {
        ConsoleSender.toConsole("Waiting for async saves to complete (scan took " + scanDuration + "s)...");

        // 立即获取第一次文件修改时间快照作为基准
        Map<String, Long> lastSnapshot = Utils.getTimeSnapshotForAllFilesUnderPaths(backupConfPaths, ignorer);

        // 计算单次等待时间
        long singleWaitTime = Math.max(Constants.STREAMING_UPLOAD_MIN_WAIT_SECONDS, scanDuration * 2);
        long totalWaitTime = 0;

        while (totalWaitTime < Constants.STREAMING_UPLOAD_MAX_TOTAL_WAIT_SECONDS) {
            ConsoleSender.toConsole("Waiting for " + singleWaitTime + "s... (already waited for " + totalWaitTime + "s before)");
            Thread.sleep(singleWaitTime * 1000);
            totalWaitTime += singleWaitTime;

            // 重新扫描文件修改时间
            Map<String, Long> currentSnapshot = Utils.getTimeSnapshotForAllFilesUnderPaths(backupConfPaths, ignorer);

            // 比较修改时间快照
            if (currentSnapshot.equals(lastSnapshot)) {
                // 无变动，结束等待
                ConsoleSender.toConsole("No more async saves detected, proceeding with backup.");
                return;
            }

            // 有变动，更新快照，继续等待
            ConsoleSender.toConsole("Async saves detected, waiting for another " + singleWaitTime + "s...");
            lastSnapshot = currentSnapshot;

            // 检查是否即将超时
            if (totalWaitTime + singleWaitTime > Constants.STREAMING_UPLOAD_MAX_TOTAL_WAIT_SECONDS) {
                break;
            }
        }

        // 达到上限
        ConsoleSender.logWarn("Reached maximum wait time (" + Constants.STREAMING_UPLOAD_MAX_TOTAL_WAIT_SECONDS + "s), proceeding with backup anyway.");
    }
}
