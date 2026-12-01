# sebook — API Contract

> 机器可读的接口契约。当其它项目需要**依赖 sebook**（加密库、笔记树、CLI 工具）时，
> 只需阅读本文档即可接入，无需通读源码。
> 版本：对应仓库当前源码（format version 1）。License: AGPLv3。

## 1. 项目概述

**sebook**（Security Book）是一个本地、口令加密的笔记本工具集，包含三个可独立使用的能力：

| 能力 | 实现 | 依赖关系 |
| --- | --- | --- |
| 字节流密码学封装（AES-256-GCM + Argon2id） | `sebook.crypto.Vault` | 仅依赖 BouncyCastle（Argon2id） |
| 带时间戳、可合并的 JSON 节点树（笔记数据模型） | `sebook.tree.NodeTree` | 仅依赖 Jackson |
| 交互式笔记本 CLI / 任意文件加密 CLI | `sebook.cli.SebookCli` / `sebook.cli.FileToolCli` | 依赖上面两者 |

**关键设计**：`Vault` 与 `NodeTree` 互不依赖、也不依赖 CLI，可单独嵌入其它项目。
整个笔记本序列化为一个 JSON 文本，再整体加密为一个二进制文件（`.vault`）。

## 2. 代码结构与依赖关系

```
src/main/java/sebook/
├── crypto/
│   ├── Vault.java            AES-256-GCM + Argon2id 加密库（线程安全，无状态工具类）
│   └── VaultException.java   加密/文件格式相关受检异常
├── tree/
│   ├── NodeTree.java         内存中的可导航、可合并 JSON 节点树（非线程安全）
│   ├── NodeTreeException.java    树操作受检异常
│   ├── AmbiguousPathException.java  模糊匹配多义异常（继承 NodeTreeException）
│   ├── Match.java            模糊匹配结果 record
│   ├── MatchKind.java        模糊匹配结果枚举
│   └── MergeStats.java       合并统计 record
├── cli/
│   ├── SebookCli.java        交互式笔记本 REPL（入口 main）
│   └── FileToolCli.java      任意文件加密/解密/头信息查看 CLI（入口 main）
└── （测试）src/test/java/sebook/SelfCheck.java  自包含测试套件（main）
```

```mermaid
graph TD
    SC[SebookCli REPL] --> NT[NodeTree]
    SC --> V[Vault]
    SC --> ME[MergeStats]
    SC --> MP[AmbiguousPathException / Match]
    FC[FileToolCli] --> V
    NT -->|"Jackson JsonNode/ObjectNode"| JK[jackson-databind]
    NT --> MS[MergeStats<br/>merge 返回值]
    V --> BC[bcprov-jdk18on<br/>Argon2id]
    V --> JCE[JDK javax.crypto<br/>AES/GCM/NoPadding]
```

构建产物（`.\build.ps1`）：`dist\sebook.jar`（Main-Class: `sebook.cli.SebookCli`）、`dist\lib\*.jar`、`dist\filetool.cmd`。
第三方依赖（vendored 于 `lib/`）：`jackson-databind/core/annotations 2.18.2`、`bcprov-jdk18on 1.79`。
运行要求：JDK 17+，无 Maven/Gradle。

## 3. 数据结构

### 3.1 笔记本 JSON 树（NodeTree 序列化格式 / `.export` 的明文格式）

每个节点都是 JSON 对象，带自有时间戳与类型标记：

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `ts` | number | 该节点最后修改时间（epoch 毫秒）。**保留键** |
| `nt` | `"d"` \| `"v"` \| 缺省 | 类型：`"d"`/缺省=目录，`"v"`=值节点。**保留键** |
| `val` | 任意 JSON | 仅值节点有，载荷（string/number/boolean/array/object/null）。**保留键** |

规则：
- 目录节点的其余键即其子节点名；`ts`/`nt`/`val` 是保留键，不可作为子节点名。
- 写入值会更新该值的 `ts` **及所有祖先直至根**；写入相同值是 no-op，不改 `ts`。
- 导航是只读的，永不改 `ts`。
- 每个值自带 `ts`，因此同一目录下不同值在合并时独立判决。

```json
{
  "ts": 1794312289193,
  "nt": "d",
  "title": { "ts": 1794312289193, "nt": "v", "val": "root" },
  "work": {
    "ts": 1794312289193,
    "nt": "d",
    "deep": { "ts": 1794312289193, "nt": "d",
              "note": { "ts": 1794312289193, "nt": "v", "val": "hello" } }
  }
}
```

### 3.2 Vault 文件二进制布局（大端，format version 1）

```
padLen    1 byte   0..255；随机前缀填充长度（无 magic bytes，防指纹）
padBytes  padLen   随机噪声（内容被忽略）
version   1 byte   恒为 1
kdf       1 byte   0x13=Argon2id（当前唯一支持解密的），0x00=Argon2i，0x01=Argon2d
memKiB    4 byte   Argon2 内存代价（KiB）
iter      4 byte   Argon2 时间代价（迭代次数）
parallel  1 byte   Argon2 lanes
keyLen    1 byte   恒为 32
saltLen   1 byte   恒 >= 16
salt      saltLen
nonce     12 bytes
ciphertext 剩余     AES-256-GCM 输出（含 16 字节 auth tag）
```

- 整个 header（含 salt/KDF 参数）作为 GCM 的 AAD 被认证，**不可被降级/篡改**。
- 解密时 KDF 参数有界校验：内存 8 MiB–1 GiB、迭代 1–1000、parallelism 1–64（防 DoS）。
- 错误口令与文件被篡改**不可区分**，均表现为 GCM tag 校验失败。

## 4. API 参考（按文件分组）

### 4.1 `sebook.crypto.Vault` — 口令加密工具类（线程安全，静态方法）

用途：把任意 `byte[]` 明文封装成自包含的加密 blob，或读回。不感知文件系统之外的语义（`*ToFile` 除外）。

```java
package sebook.crypto;

public final class Vault {
    public static final int VERSION = 1;              // 文件格式版本
    public static final int MAX_PAD_LEN = 255;
    public static final int KDF_ARGON2ID = 0x13, KDF_ARGON2I = 0x00, KDF_ARGON2D = 0x01;
    public static final int DEFAULT_MEMORY_KIB = 65536; // 64 MiB
    public static final int DEFAULT_ITERATIONS = 3;
    public static final int DEFAULT_PARALLELISM = 1;
    public static final int KEY_LEN = 32, SALT_LEN = 16, NONCE_LEN = 12, TAG_BITS = 128;

    // KDF
    public static byte[] deriveKey(char[] password, byte[] salt);
    public static byte[] deriveKey(char[] password, byte[] salt,
                                   int memoryKib, int iterations, int parallelism); // 返回 32 字节，调用方负责 wipe

    // 内存加解密（不触碰文件）
    public static byte[] encrypt(byte[] plaintext, char[] password) throws VaultException;
    public static byte[] encrypt(byte[] plaintext, char[] password,
                                 int memoryKib, int iterations, int parallelism) throws VaultException;
    public static byte[] decrypt(byte[] fileBytes, char[] password) throws VaultException;

    // 文件读写（原子写：临时文件 + rename；临时文件只含密文）
    public static void encryptToFile(Path file, byte[] plaintext, char[] password) throws VaultException;
    public static void encryptToFile(Path file, byte[] plaintext, char[] password,
                                     int memoryKib, int iterations, int parallelism) throws VaultException;
    public static byte[] decryptFromFile(Path file, char[] password) throws VaultException;
    public static void writeAtomically(Path target, byte[] data) throws IOException;

    // 免口令的结构检查 / 头信息
    public static boolean isVaultFile(byte[] data);   // 仅长度弱检查（格式无 magic）
    public static HeaderInfo inspect(byte[] fileBytes) throws VaultException; // 解析明文头，不需口令、不解密

    // 内存卫生
    public static void wipe(char[] password);
    public static void wipe(byte[] data);

    public record HeaderInfo(int version, int kdf, int memoryKib, int iterations,
                             int parallelism, int keyLen, int padLen, int saltLen,
                             int nonceLen, long ciphertextLen, long totalLen,
                             byte[] salt, byte[] nonce) {   // salt()/nonce() 返回防御性拷贝
        public String kdfName();                            // "Argon2id" 等
    }
}
```

约束与行为：
- `password` 为 null 或空 → `IllegalArgumentException`；`plaintext` 为 null → `IllegalArgumentException`。
- `decrypt` 遇到非 Argon2id KDF、越界参数、坏版本 → `VaultException`；GCM 失败 → `VaultException("wrong password or corrupted vault")`。
- `inspect` 返回的 salt/nonce/KDF 参数对持有文件的任何人**可见**（明文头）。
- 调用方约定：传入的 `char[]` 口令由调用方负责 `wipe`；返回的 key/明文字节同样由调用方 `wipe`。

### 4.2 `sebook.crypto.VaultException`

```java
public class VaultException extends Exception {   // message 对人类安全：不含明文/密钥
    public VaultException(String message);
    public VaultException(String message, Throwable cause);
}
```

### 4.3 `sebook.tree.NodeTree` — 可导航、可合并的 JSON 节点树（非线程安全）

用途：笔记本的全部数据模型（导航 + 读写 + 模糊匹配 + 三路合并 + 序列化）。纯内存逻辑，不感知文件与加密。

```java
package sebook.tree;

public final class NodeTree {
    public static final String TS = "ts", NT = "nt", VAL = "val";
    public static final String NT_VALUE = "v", NT_DIR = "d";

    // 构造与序列化
    public NodeTree();                                  // 仅含根节点
    public static NodeTree fromJson(String json) throws NodeTreeException; // 结构校验，根缺 ts 自动补 now
    public String toJson();                             // 美化输出的 JSON
    public NodeTree copy() throws NodeTreeException;    // 深拷贝，结果位于根、状态为 clean

    // 节点类型判断（静态）
    public static boolean isValue(JsonNode node);
    public static boolean isDirectory(JsonNode node);
    public static JsonNode payload(JsonNode node);      // 值节点的 val，否则 null

    // 导航（只读，不改 ts）
    public String pwd();                                // "/" 或 "/a/b"
    public ObjectNode current();                        // 当前节点（活引用，勿直接改）
    public void cd(String path) throws NodeTreeException;   // 绝对/相对路径、`.`/`..`，支持模糊名
    public List<String> resolve(String path) throws NodeTreeException;  // 解析路径但不移动 cwd
    public List<String> ls();                           // 子目录名（排序）
    public List<String> keys();                         // 子值名（排序）
    public List<String> allKeys();                      // 全部子名（排序）
    public boolean hasChild(String name);               // 是否存在子目录
    public boolean hasValue(String key);                // 是否存在值

    // 读写值
    public JsonNode get(String key);                    // 载荷，缺失/是目录则 null
    public JsonNode entry(String key);                  // 整个节点（含自己的 ts）
    public void set(String key, JsonNode value) throws NodeTreeException; // null 存为 JSON null；相同值 no-op
    public boolean clear(String key) throws NodeTreeException;            // 删值，返回是否存在

    // 目录
    public void mkdir(String name) throws NodeTreeException;   // 名字不得含 '/'、不得保留键/重名
    public boolean rmdir(String name) throws NodeTreeException; // 递归删目录；删 cwd 自身会上移一级

    // 路径随机访问（精确匹配，无模糊回退）
    public ObjectNode nodeAt(String path) throws NodeTreeException;
    public List<String> resolvePathExact(String path) throws NodeTreeException;

    // 状态
    public long ts();                                   // 当前节点时间戳
    public boolean isDirty();
    public void markClean();
    public void touchParents();                         // 直接改过节点对象后，手动向上传播 ts 并标脏

    // 模糊匹配
    public Match match(String name);                    // 对当前节点的子名模糊查找

    // 合并（核心）
    public MergeStats merge(NodeTree other) throws NodeTreeException; // other 不被修改；cwd 重置到根

    // 调试
    public Map<String, ObjectNode> flatten();           // 绝对路径 -> 节点的深度优先只读视图
}
```

异常与语义要点：
- 所有操作失败抛 `NodeTreeException`（受检）；模糊多义时抛 `AmbiguousPathException`（含 `candidates()`）。
- 保留键 `ts`/`nt`/`val` 不能作为子名创建/重命名/删除。
- `cd` 只能进入目录；段解析为值节点时抛 `NodeTreeException`。
- 合并规则（详见 `docs/merge-algorithm.md`）：
  - 只做加法，**从不删除**：只在本方存在的路径永远保留。
  - 目录按路径对齐递归合并，绝不整棵替换（新的分支 ts 不会清掉本方独有内容）。
  - 值冲突：按值**自己的** `ts` 比新旧，新的胜出；平手保留当前值。
  - 合并后 `ts = min(max(importedTs, currentTs), now)`，绝不落在未来。
  - 合并结果与本树相同时为 no-op：不标脏。合并后工作目录回到根。
  - 类型冲突（一边目录一边值）：较新者整棵胜出，平手保留当前形状。

### 4.4 `sebook.tree` 其余类型

```java
// 合并统计（merge 返回值）
public record MergeStats(int added, int updated, int kept,
                         int valuesAdded, int valuesUpdated, int valuesKept,
                         int fillsNormativeTs) {
    public boolean changed();     // added + updated + valuesAdded + valuesUpdated > 0
    public String describe();     // 一行人类可读摘要（.import 使用）
}

// 模糊匹配结果
public record Match(MatchKind kind, String query, String matched, List<String> candidates) {
    public boolean isResolved();  // kind == EXACT || kind == FUZZY_UNIQUE
}
// candidates 恒为不可变拷贝；matched 仅 EXACT/FUZZY_UNIQUE 时非 null

public enum MatchKind { EXACT, FUZZY_UNIQUE, FUZZY_AMBIGUOUS, NONE }

public class NodeTreeException extends Exception { ... }        // 树操作失败
public class AmbiguousPathException extends NodeTreeException { // 多义匹配
    public AmbiguousPathException(String message, List<String> candidates);
    public List<String> candidates();                            // 不可变
}
```

模糊匹配算法（`NodeTree.match` / 路径段解析）：精确匹配优先 → 忽略大小写 → 子串包含（视为距离≤1）→ Levenshtein 距离；阈值 `max(1, len/3)`；唯一命中即采用，多个命中抛 `AmbiguousPathException`。

### 4.5 `sebook.cli.SebookCli` — 交互式笔记本 REPL（入口）

```
java -jar dist\sebook.jar [vaultPath]     # 默认 ./sebook.vault；不存在则新建
```

REPL 命令（均以 `.` 开头；带空格的值需双引号；别名在括号内）：

| 命令 | 作用 |
| --- | --- |
| `.help` (`.h` `.?`) | 帮助 |
| `.cd <path\|name>`（无参数=回根） | 进入目录并列出内容；支持 `/a/b`、`a/b`、`..`、`.` 与模糊名；值不可进入 |
| `.pwd` | 打印当前路径 |
| `.ls` / `.ll` | 列出子目录与值；`.ll` 附时间戳（值同样截断为单行） |
| `.get <path\|name>` (`.cat`) | 完整打印单个值：不截断、保留换行、文本不加 JSON 引号；目标为目录时只报告目录信息 |
| `.grep <text>` | 列出全库中正文包含 `text`（忽略大小写）的所有值的路径 |
| `.set <key> <value>` | 设置值（文本原样存储），随后列出当前节点 |
| `.rm <name> [--force]` (`.rmdir`) | 删值或目录（目录默认需确认，`--force` 跳过） |
| `.mkdir <name>` | 建子目录 |
| `.save` | 口令输两遍，加密+自校验后原子写盘 |
| `.export <file>` | 导出**明文** JSON（需输入 `yes` 确认） |
| `.import <file>` | 将明文 JSON 笔记本合并进当前树（先合并到副本，失败则不动原树） |
| `.discard` (`.reload`) | 丢弃未保存修改，从磁盘重载 |
| `.pass <length>` | 生成随机口令（长度 4–256，默认 16；四类字符各保证至少一个） |
| `.exit` (`.quit` `.q`) | 退出（有未保存修改会提示确认） |

对外可复用的静态工具方法（`sebook.cli.SebookCli`）：

```java
public static String generatePassword(int length); // SecureRandom，含小写/大写/数字/符号各≥1
public static String renderValue(NodeTree tree, String target) throws NodeTreeException;
                                                    // 按 .get 的规则解析并渲染完整值（不截断、保留换行；
                                                    // 目录返回 "<dir /path>"）
static String[] tokenize(String line);             // 按空白切分，支持双引号（包私有）
```

行为要点：解锁最多尝试 3 次；新建口令至少 8 字符；`.save` 会先加密再解密自检，失败则不写盘；退出时有未保存修改会警告。

### 4.6 `sebook.cli.FileToolCli` — 任意文件加密 CLI（入口）

```
dist\filetool.cmd encrypt <input> [output] [--force|-f]   # 默认输出 <input>.enc
dist\filetool.cmd decrypt <input> [output] [--force|-f]   # 默认去掉 .enc，否则加 .dec
dist\filetool.cmd info <file>                             # 免口令查看头信息（含 salt/nonce 十六进制）
# 等价别名：enc/e、dec/d、info/i；help/-h/--help
```

- 密码只从交互输入读取（加密时读两遍且 ≥8 字符），**永不接受命令行参数**。
- 已存在输出文件不覆盖，除非 `--force`。
- `info` 不解密、不需密码，仅报告结构字段。
- 退出码：`0` 成功，`1` 运行错误（Vault/IO），`2` 用法错误。

## 5. 文件依赖关系

- `SebookCli.java` → `Vault`（加解密/原子写/口令缓冲擦除）、`NodeTree`（数据模型）、`MergeStats`、`AmbiguousPathException`、`Match(Kind)`、Jackson `JsonNode`。
- `FileToolCli.java` → `Vault`、`VaultException`（不依赖 tree）。
- `NodeTree.java` → Jackson `ObjectMapper/JsonNode/ObjectNode`、`MergeStats`、`Match`、`MatchKind`、`NodeTreeException`、`AmbiguousPathException`（不依赖 crypto/cli）。
- `Vault.java` → BouncyCastle `Argon2BytesGenerator`、JDK `javax.crypto`（不依赖 tree/cli）。
- 运行时数据流：`.save` = `NodeTree.toJson()` → UTF-8 bytes → `Vault.encrypt` → `Vault.writeAtomically`；加载 = `Vault.decryptFromFile` → `NodeTree.fromJson`。

## 6. 调用示例

### 6.1 仅加密任意字节流（嵌入 Vault）

```java
import sebook.crypto.Vault;
import sebook.crypto.VaultException;

byte[] secret = "note to hide".getBytes(java.nio.charset.StandardCharsets.UTF_8);
char[] password = "correct horse battery".toCharArray();
try {
    byte[] file = Vault.encrypt(secret, password);       // 自包含加密 blob
    Vault.writeAtomically(java.nio.file.Path.of("note.enc"), file);

    byte[] plain = Vault.decryptFromFile(java.nio.file.Path.of("note.enc"), password);
    // ... 使用 plain ...
    Vault.wipe(plain);
} catch (VaultException e) {
    // 口令错误或文件损坏（二者不可区分）
} finally {
    Vault.wipe(secret);
    Vault.wipe(password);
}
```

### 6.2 构建/读取/合并笔记本（嵌入 NodeTree）

```java
import sebook.tree.NodeTree;
import sebook.tree.MergeStats;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

NodeTree t = new NodeTree();
t.mkdir("work");
t.cd("work");
t.set("user", JsonNodeFactory.instance.textNode("alice"));
t.set("password", JsonNodeFactory.instance.textNode("s3cret"));
String json = t.toJson();                       // 可存为明文 JSON

NodeTree loaded = NodeTree.fromJson(json);      // 结构校验的反序列化
loaded.cd("/");
MergeStats stats = t.merge(loaded);             // 三路合并，只增不删
System.out.println(stats.describe());
```

### 6.3 端到端：口令加密的笔记本

```java
import sebook.tree.NodeTree;
import sebook.crypto.Vault;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

char[] password = "my-passphrase".toCharArray();
NodeTree book = NodeTree.fromJson(new String(
        Vault.decryptFromFile(Path.of("my.vault"), password), StandardCharsets.UTF_8));
Vault.wipe(password);

book.cd("/");
book.set("title", JsonNodeFactory.instance.textNode("hello"));
byte[] plain = book.toJson().getBytes(StandardCharsets.UTF_8);
Vault.encryptToFile(Path.of("my.vault"), plain, "my-passphrase".toCharArray());
Vault.wipe(plain);
```

## 7. 兼容性与注意事项

- **线程安全**：`Vault` 线程安全；`NodeTree` **非线程安全**，需外部串行化访问。
- **保留键**：`ts`/`nt`/`val` 不能作为子节点名。
- **合并只增不删**：删除需显式调用 `clear`/`rmdir`（CLI 的 `.rm`）。
- **明文出口**：`.export` 是唯一把明文写到磁盘的路径（带确认）；`Vault` 本身不写明文。
- **大文件**：`FileToolCli` 整文件读入内存，超大文件需相应 `-Xmx`。
- **版本**：Vault 文件格式 version=1，仅支持解密 `kdf=Argon2id(0x13)`。
- **无 magic bytes**：`isVaultFile` 只做长度弱检查，不能作为格式断言。
