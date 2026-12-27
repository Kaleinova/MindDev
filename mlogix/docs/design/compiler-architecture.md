# MLogiX 编译器架构与 IR 分层设计

| 项目 | 内容 |
| --- | --- |
| 状态 | 草案 v0.18：分层、递归、闭包、`extern`、effect 保序、`Int`/`Num`/`?Int`、`@` 白名单、字段取代 `sensor`、`$[...]` 属性、`Option<T>`/`Null`/`Some`、非空不变式、`??` 判据、`?T` 前缀与联合拒绝、分区不区分客户端已定；R3 已定（宏）；R12 已落地；M0 已落地；`Symbol.values` 已移除 |
| 适用范围 | `mlogix/src/compiler/` 及后续的中端/后端 |
| 读者 | 编译器实现者、语言设计者、后续接手的 agent |
| 维护约定 | 本文件中的**分层**、**不变量**、**决策（D1–D35）** 一旦改动，必须同步更新本文件，否则视为设计回归 |
| 相关文档 | [语义分析设计](semantic-analyzer.md)、[语法速通](../grammar/fast-learning.md) |

---

## 0. 文档定位

这是一份**长期参考**文档，回答三类问题：

1. **目标机器到底长什么样**（第 1 节）——所有后端决策的事实来源。游戏版本会变，事实有变就改这一节。
2. **编译器为什么分成这几层**（第 5–6 节）——每层的职责、数据结构、不变量、退出条件。
3. **为什么这么定**（第 8 节）——每个关键子系统的取舍与代价数字，避免后人推翻结论却重复踩坑。

本文档**不是**语法参考，也不描述前端已有的词法/语法/类型推断细节（那些见 `semantic-analyzer.md` 与源码）。

---

## 1. 目标环境事实基线

> 这一节是**事实**，不是设计。凡是与游戏源码不符的地方，以源码为准并回改本节。
> 标注 ⚠️ 的条目来自二手资料或用户口述，尚未逐条对照源码验证。v0.2/v0.3 已核验的条目见附录 D。

### 1.1 执行模型

- 程序是**一维指令数组**，`@counter` 是索引。执行是 `instructions[counter.numval++].run()`——**先自增再执行**，所以指令执行期间 `@counter` 已经指向**下一条**。所有 `set @counter` / 相对寻址类技巧都要按这个偏移算。
- 一行一条指令，指令名 + 若干参数，空格分隔。
- 执行到最后一条后 `@counter` 越界，下一次取指自动重置为 0（**隐式无限循环**）。`end` 等价于把 `@counter` 设为 `length`。
- **标签与注释不是指令**，不占数组位置，不计入指令数。**标签由游戏解析**：`jump` 的目标写成标签名（非整数 token），游戏在导入时换成行号，编译器不必自己换算（见 6.6）。
  - 推论：CFG 的边（标签）是"免费"的，但 `jump` 指令本身要花钱。
  - 推论：文件末尾的裸标签会"踩空"（指向 `length`，行为不可靠），这是**必须检查的合法化规则**。
- 每 tick 执行 `accumulator += edelta() * ipt`，当 `accumulator >= 1` 时执行一条并减 1。
- `accumulator` 上限为 `maxInstructionScale * ipt`（默认 `maxInstructionScale = 5`）。**卡顿后不会补偿性爆发**。
- `wait` 会设置 `yield`，中断当前 tick 的剩余配额，并在后续 tick 累计 `curTime`。

### 1.2 处理器等级与 target profile

| profile | 建筑 | `@ipt` | 链接范围 | 特权 | 指令上限 |
| --- | --- | --- | --- | --- | --- |
| `MICRO` | 微型处理器 | 2 | 10 | ✗ | 1000 |
| `LOGIC` | 逻辑处理器 | 8 | 22 | ✗ | 1000 |
| `HYPER` | 超级处理器 | 25 | 42 | ✗ | 1000 |
| `WORLD` | 世界处理器 | 8（`setrate` 可到 1000） | 全图 | ✓ | 1000 |

- 特权指令（`setrate`/`getblock`/`setblock`/`spawn`/`bullet`/`status`/`setrule`/`message`/`cutscene`/`effect`/`explosion`/`fetch`/`getflag`/`setflag`/`setprop`/`playsound`/`playmusic`/`setmarker`/`makemarker`/`localeprint`/`sync`/`query`/`clientdata`/`weather*`/`spawnwave`）**只能跑在 `WORLD` 上**。
- 推论：语言里只要出现了需要特权的操作，该产物就被"钉"在 `WORLD` 上，需要编译期诊断。
- 推论：`@ipt` 差 500 倍，所以**分区算法的时间成本是 `指令数 / ipt`，不是指令数**。

### 1.3 存储层级

| 存储 | 容量 | 可存什么 | 访问方式 | 跨处理器 |
| --- | --- | --- | --- | --- |
| **变量槽** | 无限（写了名字就有） | number / object / string / null | 直接用名字，1 条指令 | 只能经 `read/write @this "名字"` |
| Memory Cell | 64 槽 | 任意值（number 或 object） | `read`/`write` + **数字索引** | ✓ 共享建筑 |
| Memory Bank | 512 槽 | 任意值（number 或 object） | `read`/`write` + **数字索引** | ✓ 共享建筑 |
| world-cell | 512 槽 | 任意值（number 或 object） | 同上 | ✓ 特权建筑 |
| 处理器变量表 | 无限 | 任意值 | `read`/`write @this "名字"` | ✓ 有 1 tick 帧差 |
| 全局 flag | 无限 | number | `setflag`/`getflag`（仅 WORLD） | ✓ |
| 单位 `flag` | 1 number / 单位 | number | `ucontrol flag` / `sensor @flag` | ✓ 分布式 |
| 建筑字段 | — | number / object | `control` / `setprop` / `sensor` | ✓ |

**关键修正（D9，已对源码确认）**：早期资料称"内存块只能存 double"，**已过时**。实现是 `Object[] objectMemory` + `double[] numberMemory` 两个并行数组 + 一个 `sentinel` 标记——**每个槽位是 tagged union**（要么 number 要么 object），初值为数字 `0`（`MemoryBlock.java:54-66`）。

**容量不要硬编码**：`memoryCapacity` 在 `MemoryBlock` 里默认 **32**，由实例覆盖（cell 64 / bank 512 / world-cell 512）。而且 `sensor mem @memoryCapacity` 运行时可读（`MemoryBlock.sense`），所以 L3 布局层应当在运行时探测容量，而不是把 64/512 写死——模组改容量时也不会错。

这条影响三处：

1. `Array<Unit>` 等对象数组合法，数组不必降级成"只能装数字"。
2. 闭包环境可以装箱进内存块，逃逸闭包在**数据层面**可行（成本转移到生命周期管理）。
3. cell/bank 是**建筑级共享设备**：两个处理器链接同一个 bank 即构成零协议共享内存，这是自动分区的首选通信介质。

### 1.4 指令语义要点（与编译相关）

- **数值全是 double**。位运算强制转 `long` 再转回。`idiv` 是向下取整除法，`mod` 符号随被除数，`emod` 恒非负。
- 三角函数输入/输出都是**度数**。
- `equal`（`==`）有 `1e-6` 容差；`strictEqual`（`===`）无容差且要求类型一致。
- 对象参与数值运算时 `num()` 返回 `1`（非 null）/ `0`（null）。所以对象"真值"可用，但算术无意义。**注意 `null == 0` 为真**，判空只能用 `===`。
- **写入常量变量会被静默忽略**：`set 10 5`、`set @time 0` 都不报错但无效。代码生成绝不能产出这类指令。
- `noop` **占一个指令位**。
- 未知指令会被解析成 `noop` 而非报错 —— 所以拼写错误是**静默**的，编译器应当自己把握这一风险。
- **内存越界**：读返回 **`null`（对象）**，不是 `NaN`（`MemoryBlock.read`，注释明写 "instead of 0"）；写静默忽略。
- **`sensor` 读不到的属性**：数值类返回 `NaN`（`default -> NaN`），对象类返回 `null`。而 NaN 一旦写回变量就会变成 `null`（见 6.1）。
- **每行最多 16 个 token**（含指令名），超出直接报 "Line too long"。
- **分词只按 6 个字符切**：`\n`、空格、`\t`、`#`、`;`、`"`。因此变量名的合法字符集几乎是"除这 6 个以外任意"，比常规标识符宽松得多；`;` 同时充当语句分隔符。
- **`setrate` 只对特权处理器有效**：非特权调用被 clamp 到 `instructionsPerTick`（普通处理器无法提速）；只有 `WORLD` 覆盖了 `maxInstructionsPerTick = 1000`。
- **`jump` 的目标有两种写法**：整数 → 行号；非整数 → 标签名，由游戏解析。标签**独占一行且以 `:` 结尾**，**不能是纯数字**（会被当成行号），最多 **500** 个，重名直接报错。
- **特权指令在非特权处理器上会被静默丢弃**（解析成 `InvalidStatement`），不报错——所以"用了 `spawn` 却编译到普通处理器"必须在编译期拦住。

### 1.5 隐藏状态与副作用

逻辑指令不是纯函数。以下状态会让"看起来等价"的两条指令**语义不同**：

| # | 状态 | 位置 | 写 | 读 | 跨处理器 | 优化禁忌 |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | `graphicsBuffer`（≤256） | 处理器私有 | `draw *` 追加 | `drawflush` 取走并清空 | ✗ | 命令流顺序敏感（`color`/`stroke`/`translate` 有状态），不可重排/合并 |
| 2 | `textBuffer`（≤400 字符） | 处理器私有 | `print`/`printchar`/`format`/`localeprint` 追加 | `printflush`/`draw print`/`message` 取走并清空 | flush 后可见 | 同缓冲区内可合并；跨 flush 不可重排。**不可读**，所以运行期无法做字符串拼接 |
| 3 | `@counter` | 处理器私有 | `set`/`jump`/`end`/`stop`/`wait` | 取指 | 可被别的处理器远程改 | 控制效果，不能当纯值 |
| 4 | `@unit` + `binds[typeId]` 计数器 | 处理器私有 | `ubind` | `ucontrol`/`uradar` | ✗ | **最危险**：连续两次 `ubind @mono` 绑到不同单位，CSE 会把"轮流控全部"退化成"只控一个" |
| 5 | `memory[]` | 建筑级 | `write`/`setprop` | `read`/`sensor` | ✓ | 读者对编译器不可见，死写不能随便消 |
| 6 | 实体/建筑字段 | 世界状态 | `ucontrol`/`control`/`setprop`/`status` | `sensor`/`uradar`/`ulocate` | ✓ | 有帧差与缓存，非纯函数 |
| 7 | 隐藏缓存与计时器 | 处理器私有 | 指令自身 | 指令自身 | ✗ | `uradar`/`ulocate`/`radar` 有 **30 tick 缓存**（`timer.get(30f)`）；`wait` 有 `curTime`；`@time`/`@tick` 是 volatile |

**优化器必须把第 4、7 类建模成"读写同一个隐藏资源"**，否则会产生静默错误代码。

**雷达缓存的粒度（源码确认）**：`RadarI` 的 `timer` / `lastTarget` / `lastSourceBuild` 是**指令实例自己的字段**，不是处理器的字段。所以：

- 同一条 `radar` 指令在 30 tick 内不重算；
- **改 `sort` 参数不会立即生效**——时间没到就复用旧结果；
- `target1/2/3` 在游戏编辑器里是**选择项而非变量**，运行时不可能变，所以它天然不参与"缓存键"。
- 推论：把一条 `radar` 复制成两条**不会**共享缓存，各自的 timer 独立。

### 1.6 执行与同步模型

**两个不同的轴，不要混为一谈。**

**(a) 单客户端内的处理器顺序**：同一 tick 内，多个处理器**按固定顺序**依次执行完各自的配额，所以"同 tick 内 A 写、B 读"的结果取决于执行顺序；跨 tick 无歧义。

**(b) 跨客户端（多人）**：**逻辑在每个客户端上各自独立执行，所有语句都不同步**。"参数相同 → 结果相同"只是确定性，不是同步保证。游戏甚至专门提供了**故意不同步**的内置变量，例如 `@clientName`（当前客户端玩家名，仅 `WORLD` 可用）——`print @clientName` 在每个客户端会打印不同内容。

**对编译器的含义**：

- 编译器**不建模同步**，也不假设"同一变量在所有客户端一致"。这不是代码生成能解决的问题，而是逻辑作者的语义责任。
- 需要一致性的状态，只能由逻辑自己写进**会被同步的建筑**（内存块 / 消息块 / 显示屏），而这些写入本身有延迟——这是独立课题，列入 1.8 的待验项。
- 无头服务器上 `draw` 系列**完全不执行**（`Vars.headless` 短路），所以"客户端看到画面"与"服务端状态"本来就可以不同。
- 分区推论不变：跨分区通信至少 3–6 条指令并引入顺序依赖，**能不分就不分**。
- **R5 已定：分区层不区分客户端**（D36）。各客户端跑的是同一份产物、同一套分区方案，
  编译器既不按客户端拆分区，也不为"客户端 A 与客户端 B 看到不同状态"生成任何协议。
  理由：① 逻辑本来就各自独立执行，做不到"让某客户端看到另一客户端的状态"；
  ② 若按客户端差异拆分区，通信协议会随人数与身份变化，而产物是静态的、只有一个；
  ③ 唯一可观察的差异点是 `@client*` 全局量（故意不同步），把它当 volatile 读即可（8.8），
  不需要分区层介入。需要跨客户端一致性的状态仍然只能由逻辑自己写进会被同步的建筑（1.6）。

### 1.7 命名空间

以下三者**共享同一个标识符空间**，这是最容易被忽略的坑：

1. 用户定义的变量名（写了就有槽）。
2. 玩家在编辑器里给链接建筑的命名（`conveyor1`、`cell1` 等）。
3. `@` 开头的全局量——**注意这也是一个"大杂烩"空间**：全局量（`@this`、`@time`）、content（`@copper`）、**LAccess 传感器**（`@health`）、对齐常量、颜色、音效全部注册在同一个 `@` 表里（`GlobalVars.init()`）。只读，`@counter` 除外。

推论：

- 玩家在游戏里改建筑名 → 编译器**不可能静态知道**，所以外部建筑必须显式声明（见 8.5）。
- 编译器生成的临时变量名必须有一套**不可碰撞的 mangling**（见 7.4）。
- 跨处理器通信靠变量名当键 → **变量名是 ABI**，被导出的名字不能被重命名或合并。
- **`@link` 名优先于用户变量**（同名时链接胜出）。这就是编译器临时变量必须用 `__` 前缀的直接理由。
- `@` 原样暴露会让用户撞上"`@health` 到底是传感器还是 content"的歧义，所以语言只放行白名单（见 8.8）。

### 1.8 仍需复核的事实

第 1.1–1.7 的条目已对照 `reference/Mindustry` 逐条核过（核实记录见附录 D）。剩下这些**要么依赖版本/模组，要么必须实测**：

- 模组环境下的 content 数量与逻辑 ID 映射（`logicids.dat`）——会变，编译器不应硬编码。
- 跨客户端同步的**具体边界**：哪些指令的写入会被同步、延迟多少、冲突时谁赢。1.6 只确定了"不同步"这一层，细节需要起服务器实测。
- 建筑被摧毁后，持有其引用的变量读到什么。（单位已确认：字段冻结 + `@dead=1` + `@controlled=0` + `@controller=null`；建筑未验。）
- `@clientName` 这类客户端变量的**完整清单**。
- 内存块在多人模式下的序列化时机与带宽（大 bank 频繁写的影响）。
- `world-cell` 的 `readable`/`writable` 规则是否与 `world-message` 一致。

---

## 2. 语言范围

### 2.1 前端已具备（AST 层）

`fn`、`struct`（含字段默认值与方法）、`enum`（单元/元组/结构体变体）、`match`、`for`、`while`、`break`/`continue`（可带标签）、`use`（模块导入）、泛型、元组、数组字面量、索引、范围、`self` 隐式接收者、**类型标注**（`Expr.TypeAnnotation`，形如 `x: Num`、`x: ?Num`、`x: Array<?Num>`；联合类型 `A | B` 在 parser 就报错，D34）。

已有 6 个 PassId：`PARSING`、`RESOLUTION`、`DESUGAR`（M0 起为 AST → HIR，见 6.1）、`TYPE_INFERENCE`（M0 起在 HIR 上运行）、`DATAFLOW`（空壳）、`EXHAUSTIVENESS`。

### 2.2 规划中

| 特性 | 状态 | 影响层 |
| --- | --- | --- |
| 函数 | 已解析，未下降 | L2–L4 |
| 结构体 | 已解析，未下降 | L3（SROA / 装箱） |
| 闭包 | 未实现 | L2（转换）、L3（环境布局）、L4（间接调用） |
| 宏 | **R3 已定**：先做值级 comptime（A），语法宏后置且取 D 的卫生语义 | L1 之前的 AST 级 |
| `Array` / `Map` | 未实现，**语言可见** | L3（bank 映射、多 bank 拼接） |
| 字符串一等值 | 未实现，**已定为一等值** | L2/L3（常量池、比较语义） |
| 递归 | 未实现，**C 方案** | L2（SCC）、L3（栈帧） |
| 自动分区 | 未实现，**已定为自动** | L5 |
| 外部链接声明 `extern` | 未实现，**已定为独立关键字** | L1（符号表）+ L3（容量） |

### 2.3 明确不做 / 待定

- **不做**：手写内联汇编块（至少 v1 不做；若要做，需要 L4 的"外部指令"节点与 liveness 屏障）。
- **不做**：GC。内存块的槽位释放依赖逃逸分析与区域规则。

已定（对应第 11 节的 Q）：

- **Q1**：宏先做值级 comptime（A），语法宏后置并采用 D 的卫生语义（R3）；宏定位为与编译期常量、函数内联、泛型单态化共同覆盖代码生成（11.4）。
- **Q2**：effect 策略取**保序**，不做依赖图重排。
- **Q3**：`Map` 先只支持小规模、键为数字，用线性扫描。
- **Q5**：语言层区分 `Int` 与 `Num`，底层同为 double（见 6.1）。
- **Q6**：分区后置到 M6，但 `AllocPlan`/`Budget` 预留字段。
- **Q7**：内联阈值先设"函数体 ≤ 20 条且调用点 ≤ 3"，需实测调整。
- **Q8**：变量名与链接名冲突 → 报错，不自动改名。
- **Q9**：外部链接用独立关键字 `extern`，不复用 `use`。
- **R5**：分区层**不建模客户端差异**（D36）：同一份产物在所有客户端上执行同一套分区与通信，不为"不同客户端看到不同状态"生成协议；`@client*` 只按 volatile 处理。
- **R1**：`Int / Int` → `div` 且返回 `Num`；溢出/除零运行时为 `null`（类型系统不跟踪）；`Num → Int` 用 `floor`。
- **R2**：字符串只能**编译期常量拼接**（`@textBuffer` 不可读）。

宏的卫生性与跨文件能力已定（R3，见 11.1 / 11.4）。

---

## 3. 设计目标与非目标

### 目标

1. **正确性优先**：任何优化都不能改变可观测行为，尤其是第 1.5 节的隐藏状态。
2. **预算可预测**：任何时刻都能回答"现在多少条指令、还剩多少"。超限报告要能定位到代码。
3. **生成物可读**：输出的 mlog 应当接近人类手写水平，否则无法与手写逻辑协作、无法调试。
4. **分层可测试**：每层都有可 dump 的中间表示与独立的 golden test。
5. **目标可切换**：同一份源码编译到 4 种 profile，不需要改写源码。

### 非目标

- 不追求与 C/Rust 同级的优化深度。目标机太特殊，通用优化（如激进循环变换）收益远小于"少写一条指令"。
- 不做 JIT、不做运行时。
- 不保证跨版本的产物二进制兼容（游戏版本变化会改指令集）。

---

## 4. 核心设计原则

> 这 9 条是后面所有取舍的依据。与直觉冲突的地方都标了理由。

**P1 — 唯一的硬通货是指令条数。**
常规后端优化寄存器压力与延迟；这里变量槽无限且免费，唯一稀缺的是"1000 条"和"每 tick 能执行多少条"。每个 pass 的收益都必须折算成指令条数。

**P2 — 内存槽位是第二稀缺资源，且方向与常规相反。**
常规编译器"把值放进寄存器"是优化；这里把值放进内存块是**用槽位换指令**（且通常换亏）。所以除非为了动态下标、跨处理器共享或逃逸，**默认不把东西搬进内存**。

**P3 — SSA 在这个目标上是免费的。**
变量不限量，SSA 的 φ 不需要寄存器分配来"解决"。因此可以一路保持 SSA 到最后一刻，不要把 out-of-SSA 提前。

**P4 — 变量名是 ABI，不是实现细节。**
跨处理器通信、`read/write @this "名字"` 都以名字为键。命名策略必须与优化解耦，并区分"可重命名"与"已导出"。

**P5 — 副作用默认保序，但 effect 字段从第一天存在。**
effect 是 IR 节点的结构属性，事后补要改所有节点与所有 pass。所以字段先加，优化策略先保守。

**P6 — 标签不花钱，`jump` 花钱。**
基本块布局要最大化 fall-through；不要为了"结构清晰"多插一条 `jump`。

**P7 — 下降必须单调。**
下层不得重新解释上层的语义。MIR 里出现"内存块"、MemIR 里出现"聚合值"、AMIR 里出现"泛型"，都说明分层漏了。

**P8 — 跨处理器是显式的。**
除分区层外，任何层都不应产生通信。通信边的集合是分区层的唯一产物。

**P9 — 每层只做本层能做得最好的事。**
过早下降 = 永久丢失信息。闭包在 MIR 消解、内存在 MemIR 布局、指令在 AMIR 选择，各司其职。

---

## 5. IR 分层总览

### 5.1 总表

**6 个 IR 层 + 3 个横切设施 + 2 个边界（AST / Emit）。**

```
源文件
  │
  ▼  PARSING
[L0 AST] ──────────────── 语法层，名字是字符串
  │  RESOLUTION
  ▼
[L1 HIR] ──────────────── 语义层：脱糖、DefId、具体类型、单态化
  │  MIR_BUILD
  ▼
[L2 MIR] ──────────────── 中端：CFG + SSA + effect，优化主战场
  │  LAYOUT
  ▼
[L3 MemIR] ────────────── 存储层：聚合 → 地址，分配方案落地
  │  ISEL
  ▼
[L4 AMIR] ─────────────── 机器层：mlog 指令 + 无限命名寄存器 + 标签
  │  PARTITION
  ▼
[L5 PIR] ──────────────── 分区层：多处理器切分 + 通信协议
  │  ASM_LAYOUT
  ▼
[L6 ASM IR] ───────────── 汇编层：标签分配，预算校验
  │  EMIT
  ▼
mlog 文本 / 蓝图
```

| 层 | 名称 | 输入 → 输出 | 核心职责 | 关键不变量 | 唯一性（为什么必须独立） |
| --- | --- | --- | --- | --- | --- |
| L0 | AST | 源 → 语法树 | 语法、宏展开宿主、`Span` | 未解析，名字是字符串 | 语法糖的宿主；宏在这里工作 |
| L1 | HIR | AST → 程序 | 脱糖、解析、类型标注、单态化 | 无语法糖、无泛型、名字全 `DefId`、每个表达式有具体类型 | **语言语义的终点线** |
| L2 | MIR | HIR → 函数 | CFG + SSA + effect、优化、调用形态、闭包转换 | SSA、指令带 effect、无目标机概念 | **优化的唯一主战场**（下层已丢失信息） |
| L3 | MemIR | MIR → 程序 + 分配方案 | 聚合 → 显式地址；变量/内存/常量/栈/跳转表布局 | 每个值有唯一存储位置、容量已校验 | **"用内存换指令"的唯一决策点** |
| L4 | AMIR | MemIR → 函数 | 指令选择、寻址、out-of-SSA、命名、peephole | 每条指令 1:1 可打印为一条 mlog | **目标机知识的唯一边界** |
| L5 | PIR | AMIR 全程序 → 分区程序 | 跨处理器切分、通信、共享内存、时间均衡 | 每分区 ≤1000、跨分区只有显式边 | **唯一跨分区的全局视角** |
| L6 | ASM IR | PIR → 指令序列 | 标签分配与校验、fall-through、预算校验、数据段地址 | 与最终文本一一对应；控制流用标签 | **唯一知道最终文本形态的地方** |

**最小可行子集**：L1 + L2 + L4 + L6 + Emit 即可跑通"函数 + 结构体 + 数组（单 bank）"。L3 可以先作为 L4 的一个子阶段存在，L5 最后做。但**目录与类型名一开始就按 6 层划分**，避免后期大搬家。

### 5.2 下降契约（legalization contract）

每一层对下一层的承诺，建议写成测试：

1. **L2 之前不得出现目标机概念**：不许出现 `cell`、`@counter`、`op` 之类的词。MIR 里出现"内存块"即为设计泄漏。
2. **L3 之前不得出现具体地址/槽号**。槽位分配只发生在 L3。
3. **L4 之后不得出现聚合值**。结构体/元组/枚举载荷必须是标量组或内存记录。
4. **L5 之后不得改变单分区语义**。分区层只做"搬运 + 插通信"，不重新优化函数体（否则收益无法归因、bug 无法定位）。
5. **L6 之后不得改变指令顺序**。标签本身不怕重排，但**数据段里的地址**（跳转表）会因重排失配。

---

## 6. 各层详述

### 6.0 L0 — AST（语法层）

- 现有 `Expr`/`Stmt`，全部带 `Span`，未解析。
- **宏与 comptime 在这一层之前或在这一层上工作**（AST → AST），不产生新的 IR 层。
- 值级 comptime 先做；语法宏后置且采用**卫生语义**（R3）：宏引入的标识符自动改名，调用点传入的标识符保持调用方作用域。
- 一旦进入 L1，宏就应当已经展开完毕。

#### 6.0.1 解析期定界符作用域（scope-stack）

`Parser` 维护一个**定界符作用域栈**（`(` / `[` / `{` 的 `Scope`），与递归下降的调用栈同构：

- 每个消耗开符的解析函数负责 `openScope(kind, opener)`，并在自己返回前闭合/弹出；
  `kind` 同时给出期望闭合符与 `diag.scope.*` 文案（如「函数调用实参」）。
- 闭合统一走 `closeIfMatched` / `expectClose`；遇到外层闭合符时 `abortOnForeignCloser`
  只终结最内层，控制权交还外层——所以 `foo(1 }` 不会一路吞到文件结尾。
- `recoverByTokenTree` 用真实栈判断闭合符归属：命中本层闭合符就停；无主闭合符报
  `diag.unmatched-closer` 并丢弃；到 EOF 由各层各报一条 `diag.unclosed-delimiter`。
- 缺闭合符的修复建议分三种：闭合符属于外层时**插入**（`foo(1 }` → `foo(1 )}`，外层照常闭合）；
  无配对开符且处于表达式/列表层时**替换**（`print("a"}` → `print("a")`）；
  无配对开符的语句体 stray 闭合符则报「多余」并丢弃。
  插入语义下 `fn f() { foo(1 }` 会同时报「缺 `)`」与「多余 `}`」——这是必然结果，不是重复报错。
- 约束：不预扫描 token（保持惰性 lexing）；快照只记录/恢复栈深度（`Snapshot.scopeDepth`）；
  恢复路径必须保证向前推进，否则死循环。

对应测试：`mlogix/test/parser/ParserRecoveryTest.kt`。

### 6.1 L1 — HIR（High-level IR，语义层）

**职责**

- 把语法糖全部消掉：`for`/`while`（→ `Loop` + `Break`/`Continue`）、方法调用糖（→ 显式 `self` 实参）、运算符糖、字符串插值、`use` 导入。
- `match` 保留为**原语 `Switch`**（不降成 if 链），因为 L4 需要它来决定是否生成跳转表。
- 名字全部替换为 `DefId`；所有表达式带具体类型。
- **单态化**（泛型 → 具体类型）。
- 产出 whole-program 的 `HirProgram`（不是单文件 `Stmt`）。

**不变量**

- 无泛型、无隐式接收者、无语法糖。
- 类型全部是具体类型（无 `Var`）。
- 每个聚合值（struct/tuple/enum 载荷）都是**一等值**，可以自由复制（logic 是值语义）。

**关键数据结构（示意）**

```kotlin
sealed class HirType {
    object Num : HirType()                       // double
    object Int : HirType()                       // 逻辑整数，底层同为 double（D13）
    object Str : HirType()
    data class Obj(val contentKind: ContentKind) : HirType()
    data class Struct(val defId: DefId, val fields: Seq<HirType>) : HirType()
    data class Enum(val defId: DefId, val tagType: HirType, val payload: HirType?) : HirType()
    data class Tuple(val elements: Seq<HirType>) : HirType()
    data class Func(val params: Seq<HirType>, val ret: HirType, val captures: Seq<HirType>) : HirType()
    data class Array(val element: HirType, val size: Int?) : HirType()   // size = null 表示动态
    // 没有 Null、也没有 Union：可空就是 `Option<T>`（D28 删 `Null` 类型、D34 拒绝联合），
    // 它是普通的泛型枚举实例化，落在上面的 `Enum` 分支里。
}
```

**`Int` / `Num` 的语义（D13 / D18 / D21）**：两者在 HIR 是两个类型，但**底层都是 double**——区分是纯语言层的，不产生运行时表示差异。

- 整数字面量与浮点字面量在**词法层就已区分**（`TokenType.INT` / `TokenType.NUM`）；
- `Int → Num` 隐式（零成本）；
- **`Num → Int` 用 `floor`**，必须显式转换，不做静默截断；
- `Int / Int` 用 `div`（**不是** `idiv`）。

**除法按"除数能否为 0"分两种类型（D21）**：

| 除数的静态分析结果 | 表达式类型 | 生成 |
| --- | --- | --- |
| 证明**非零** | `Num` | `op div`（1 条） |
| 可能为 0 / 无法证明 | **`?Num`** | 同一个 `op div`（1 条），**不插运行时检查** |

两条路径**生成完全相同的指令**，差别只在静态类型：`?Num` 要求调用方显式判空后才能当 `Num` 用。这把"可能除零"的代价从运行时前移到编译期，且**零指令开销**。

**同一条规则要覆盖所有除零敏感算子**（否则只堵了一个洞）：

| 算子 | 降级 | 除数可证非零 | 否则 |
| --- | --- | --- | --- |
| `/` | `op div` | `Num` | `?Num` |
| `//`（整数除法） | `op idiv` | `Int` | `?Int` |
| `%` | `op mod` | `Num` | `?Num` |
| `%%` | `op emod` | `Num` | `?Num` |

注意 `/` 永远是**真除法**（`5 / 2 = 2.5`）；要整数除法必须写 `//`。两者不能混用，这与数学直觉相反，但和 mlog 的两个算子一一对应。

**`?Int` 还是 `?Num`（R10，待定）**

`//` 的除数为零时同样产 null，于是"除数未知"时它的类型有两种可能：

| 方案 | `//` 的类型（除数未知） | 代价 |
| --- | --- | --- |
| **A. `?Int`** | `?Int` | 需要一条 `?Int → ?Num` 隐式转换；与 `+ - *` 保持一致 |
| **B. `?Num`** | `?Num` | 丢掉整数性：`arr[i // 2]` 若要求 Int 索引，就得再插一条 `op floor` |

**关键事实**：`?` 必须是**泛型**的——R9 让字段大量返回 `?Unit` / `?Building` / `?Content`（`getLink` 越界、`target` 为空、`sensor @type` 取不到）。所以 `?Int` 的边际成本约等于零。

倾向 **A**：`//` 与 `+ - *` 一样保持 Int（数学上它本来就是整数），只有"除数可能为零"带来可空性。

**但 `Int` 的实现方式很关键**：不要把 `Int` 做成带 subsumption 的子类型——那会让 HM 推断产生歧义、错误信息变差。正确做法是**在断言点插入强制转换**（`coerce(actual, expected)`），unify 本身保持严格（`Int ≠ Num`）。`Int` 在 MIR 之后**完全擦除**为 `Num`，运行期没有任何区别。

**R10 定案**：`//` 返回 `?Int`（除数可证非零时 `Int`），**索引与地址不强制 `Int`**。理由是目标机的 `read`/`write` 本来就 `numi()` 截断，强制 `Int` 只会逼出多余的 `op floor`。

**可空与联合：改用 `Option<T>`（D26）**

运行时事实：每个 logic 变量本身就是 `Num | Obj` 的 tagged union（`isobj` + `numval` + `objval`），但 tag 只有 **1 bit——数字 vs 对象**，而**语言层没有 typeof 指令**，读不到它。所以：

- `Num | T` 理论上能用 `isobj` 当 tag（`isNumber(x) ≡ strictEqual(x, x + 0)`，2 条指令）；
- 但 `Str | Unit` 这类"两个对象变体"**根本无法区分**，除非额外维护 tag 变量。

**决定：不做通用联合类型**；可空也**不引入新的类型构造子**，改用普通泛型枚举：

```mlx
enum Option<T> {
    Null
    Some(T)
}
```

**"空"的唯一化：四个 `Null` 收敛成一个**

v0.14 的代码里曾有**四个** `Null` 同时存在，这正是混乱的根源（v0.15 已按下表收敛，此表保留为理由记录）：

| 位置 | 现状 | 代码 |
| --- | --- | --- |
| **类型** | `Null` 是 prelude 里的内置类型名，可以写 `x: Null` | `BuiltinType.kt:18`、`Resolver.kt:59` |
| **值** | `null` 字面量的类型就是那个 `Null` | `BuiltinType.kt:46` |
| **类型糖** | `?T` 在 parser 里合成一个**名为 `Null` 的标识符** | `Parser.kt:1563` |
| **变体** | 拟新增的 `Option.Null` | — |

没有联合类型之后，`Null` 作为**类型**已经没有任何用途（它唯一的用途是拼 `Null | T`）。因此收敛为：

1. **删除 `Null` 类型**：`Null` 不再是类型名；`x: Null` 报错。
2. **`null` 的类型是 `Option<α>`**：`null` 就是 `Option.Null` 的惯用拼写，不再有自己的 `Null` 类型。
3. **变体保留 `Null`**：与值 `null` 同词，用户只需要记一个词，不必记"变体叫 None、值叫 null"。
4. **`?T` 直接脱糖为 `Option<T>`**：parser 不再合成 `Null` 标识符；显式 `Null | T` 因为 `Null` 不是类型而自然报错。`?` 是**前缀**，并且会下沉为通用的类型表达式前缀（`Array<?Num>` 合法）——见下面的「类型表达式文法」。

结果：语言里只有**一个"空"的概念**——`Option` 的无值变体；`null` 是它的简写。

**B 方案（变体保留 `Null`）的硬约束**：`null` 与 `Option.Null` **必须是同一个构造子**，不是"两个语义相似的东西"。所以：

- `null` 在 HIR **脱糖为 `Option.Null`**，之后只有一种表示，不存在两套类型规则；
- 二者在所有位置等价——表达式、模式、`===` 比较都接受任一种写法；
- `match` 里的 `null` 模式必须被穷尽性检查算作**已覆盖 `Null` 变体**，否则 `match { null => }` 会被误判为不穷尽；
- 诊断统一显示 `null`（更短），但接受两种写法；
- **`Null` 仍然不是类型**：用户若写 `x: Null`，报错必须明确指向"`Null` 是 `Option` 的变体，类型请写 `Option<T>`"。这是 B 方案唯一的代价，用一条高质量诊断换掉。

**顺带关掉一个洞**：既然 `null : Option<α>`，`x === null` 就要求 `x` 是 `Option<T>`。于是 `Num === null`、`0 == null` 都是**类型错误**，`null == 0` 这个运行时陷阱在编译期就消失了。

**非 Option 类型必须保证非 null**：这台机器的变量默认值是 null，所以"`Unit` 类型不为空"需要编译器维护——`let` 必须有初始化（或 definite assignment 通过），且所有可能产 null 的源（`sensor` 字段、`getLink`、`read`、`ubind`/`@unit`）都返回 `Option<T>`。详见 R15。

**类型系统零改动**——这是选 `Option<T>` 而不是 `Nullable<T>` 的关键收益：

| | `Nullable<T>`（原方案） | `Option<T>`（现方案） |
| --- | --- | --- |
| `Type` 节点 | 新增一个 sealed 分支 | **不需要**，就是 `Con(Option)` + 类型参数 |
| `TypeVisitor` / `TypeScheme` / `TypeSolver` / occurs / pretty | 每处加 case | **全部不用改** |
| 额外规则 | `T ≤ ?T`、`?A ≤ ?B` | **没有**——"`Option<Num>` 不能当 `Num` 用"由普通统一失败保证 |
| 实现成本 | 横跨五个文件的改动 | 一条注解脱糖 + 一条布局优化 |

**表示：null 即 niche，零 tag**

`Option<T>` 是"一个空变体 + 一个载荷变体"，而 logic 的 `null` 恰好是所有类型都用不到的位模式。于是可以零 tag 表示：

| 值 | 表示 | 构造成本 |
| --- | --- | --- |
| `Option.Null` | `null`（`isobj=true, objval=null`） | 0 |
| `Option.Some(x)` | `x` 本身 | **0 条指令、0 个额外变量** |

判别只有一条：`o === null`。

这是一条**通用规则**，不只对 Option 生效：**任何"恰好一个无载荷变体 + 其它变体都有载荷"的枚举都能拿 null 当 tag**；不满足这个形状的枚举才需要显式 tag 变量。

**代价与陷阱**：

1. **嵌套会塌陷**：`Option<Option<Num>>` 与 `Option<Num>` 表示完全相同，`Some(Null)` 变成 null，与 `Null` 不可分。**R14 已定：直接报错**，不给"强制加 tag"的逃生口——因为逃逸口一开，用户就得自己维护 tag，而那正是 `enum` 的职责。诊断应建议改用带显式 tag 的手写枚举。
2. `Option<T>` 的 `T` 本身是对象时（`Option<Unit>`），`Some(null)` 与 `Null` 同义——构造处要拒绝 null 实参。
3. 该优化认的是**形状**不是名字：用户自己写的 `Maybe<T> { Null, Some(T) }` 同样零成本。

**类型表达式文法（D33 / D34）**

```
typeExpr  := '?' typeAtom | typeAtom
typeAtom  := IDENT ('<' typeExpr (',' typeExpr)* '>')? | '(' typeExpr ')'
annotation := ':' typeExpr        // 不再接受 '|'
```

- **`?` 是任意位置的类型前缀**（D33）：`?Num`、`?Unit`、`Array<?Num>`、`?Array<?Num>` 都合法。
- **`|` 一律报错**（D34）：`A | B`、`?A | B` 都报"不支持联合类型"，并提示用 `Option<T>` 或 `enum`。这是**语法错误**，在 parser 报，不留给类型检查。
- 于是 `Expr.TypeAnnotation.types` 在合法代码里**恒为 1 个元素**；保留 `Seq` 只是为了报错恢复（解析完剩余 variant 再丢弃）。

**当前代码状态（v0.15 已落地）**：`typeExpr()` 已抽出，供 `annotation()`、返回值位置与 `generics()` 共用；
`?T` 直接合成 `Identifier("Option", generics = [T])`（`Option` 是真实的内置类型名，不同于旧实现伪造的 `Null`）；
`A | B` 在 parser 报 `diag.union-not-supported` 并丢弃多余分支，`Expr.TypeAnnotation.types` 恒为 1 项。
`generics` 仍是 `Seq<Expr.Identifier>`，所以 `?(Num, Str)`（可空元组）报 `diag.option-arg-not-name`；
元组类型何时能进泛型实参，与「元组类型本身的归属」一起另议，不在 R12 内。

**`?` 必须带类型原子**：`-> ?` 这种"可空任意"写法不再是合法语法，报 `diag.miss-type`
（`Null` 已删除，没有"任意可空"这个类型可写）。

**非零判定（`NonZero` 分析）**：三值格 `{非零, 可能为零, 未知}`，默认"未知"。

1. 常量折叠：字面量、常量表达式；
2. 简单证明：`abs(x) + 1`、`x * x + 1`、`len(v) + 1`、以及 `if (x !== 0)` 分支内的 `x`；
3. 其余一律"未知" → `?Num`。

**`Option<T>` 的消解**（都必须显式）：

- `a ?? b` → `select dest strictEqual a null b a`（**1 条**，见 8.9）；
- `match a { Option.Some(x) => …, Option.Null => … }` → 比较 + 条件跳转；
- `if (a === null) { … } else { … }`：`else` 分支里 `a` 收窄为 `T`（流敏感收窄，只对局部变量）；
- `a!`（断言非空）→ 直接当 `T`，**不插检查**，由用户负责。

**`Option<T>` 不能隐式参与算术**：`Option<Num> + Num` 是类型错误，必须先消解。这是刻意的——它会让"可能除零"在编译期显形。

**残余风险（必须写进语言文档）**：除数非零**不等于**结果有限——`1e308 / 1e-308` 仍然溢出成 `Inf` → `null`。所以 `Num` 的承诺只是"不会因**除零**为 null"，浮点溢出仍是运行时风险。

**`null` 的真实来源（源码确认）**：`LVar.setnum` 写回时检查 `Double.isNaN || isInfinite`，命中就把变量变成 **`null`（对象）**。所以 `0/0`、`x/0`、浮点溢出、`sqrt(-1)`、`log(-1)` 都会变 null。

**判空的坑**：`num()` 把 null 读成 `0`，而 `==` 走数值比较时两边都取 `num()`——所以 **`null == 0` 为真**。判空只能用 `===`（比较 `isobj`）或 API 的 `isNull(x)`。

**对优化的约束**（因为 `Num` 仍可能为 null）：

- **恒等式全部非法**：`x + 0 → x`、`x * 1 → x`、`x / 1 → x`；
- **可能引入非有限中间值的化简非法**：`x / x → 1`、`0 / x → 0`；
- `x - x → 0`、`x * 0 → 0` **合法**（null 参与也确实得 0）；
- 常量折叠按 `div` 的真实语义走，不得先折成代数恒等式。

```kotlin
class HirFunction(
    val defId: DefId,
    val params: Seq<DefId>,
    val ret: HirType,
    val body: HirBlock,
    val captures: Seq<Capture>,       // 仅在它是闭包体时非空
    val isClosureBody: Boolean,
)

class HirProgram(
    val functions: Seq<HirFunction>,
    val structs: Seq<StructDecl>,
    val enums: Seq<EnumDecl>,
    val links: Seq<LinkDecl>,         // 来自 extern 声明
    val comptimeValues: ObjectMap<String, ConstValue>,
)
```

**退出条件**：`HirProgram` 通过类型检查，`EXHAUSTIVENESS` 通过，宏已展开，泛型已消除。

**当前落地（M0）**

- 数据结构：`ir/hir/Hir.kt`（`HirProgram` / `HirStmt` / `HirExpr` / `HirPattern` / `HirLink`）与 `ir/hir/HirPrinter.kt`；
  `HirProgram.prelude` 承载内置声明（当前是合成的 `Option<T>`）；
- 下降：`passes/desugar/Desugarer.kt` + `DesugarPass`。`use` 不进入 HIR；`for` / `while` 归一化为
  `HirStmt.Loop`（`LoopKind` 区分形态）；`break` / `continue` 只保留目标标号。`SetVar.var` 与
  `Assign.var` 共享同一个 HIR 节点，避免类型推断看到两份左值；
- 类型推断：`TypeInferencePass` 的输入输出均为 `HirProgram`，在 `HirExpr.type` 上写回求解终态；
  `ResolutionResult` 只保留在 RESOLUTION 与测试/调试的边界；
- 声明元数据：`Symbol` 只保留 id/name/type/span/typeScheme，**不再有 `values` bag**。
  枚举变体/载荷、结构体字段/方法/类型参数个数、方法所属结构体等一律由 HIR 节点与
  `HirDeclIndex` 提供；结构体字段的语义类型与来源写回 `StructField.semanticType/typeOrigin`，
  变体载荷写回 `EnumVariant.payload`。RESOLUTION 阶段只使用与单次解析同生命周期的
  类型化临时声明表（`passes/resolution/ResolutionDecls.kt`），并把内置 `Option` 的 DefId
  通过 `ResolutionResult.builtinOption` 交给 DESUGAR 合成 prelude；
- Pipeline：`PARSING → RESOLUTION → DESUGAR → TYPE_INFERENCE`；CLI 新增 `-dump=hir`（Gradle 任务 `:mlogix:compile-hir`）；
- 过渡状态（M0 未覆盖，留待后续里程碑）：HIR 暂时沿用现有 `Type`（含推断期的 `Type.Var`），泛型
  单态化之后才满足「HIR 上无 Var」；类型表达式节点保留在 HIR 中；`extern` 链接与 comptime 值
  尚未实现；`EXHAUSTIVENESS` 的检查仍嵌在 `TYPE_INFERENCE` 求解之后，独立 pass 迁移另行安排。

### 6.2 L2 — MIR（中端）

**职责**

1. **CFG 构建 + SSA 化**：`Loop`/`Switch` → 基本块 + 终结符 + φ。
2. **调用形态决策**（见 8.1）：对每个调用点标记 `INLINE` / `DIRECT` / `FRAME` / `INDIRECT`。
3. **闭包转换**（见 8.2）：`Func` 类型的值 → `(funcId, envRecord)` 的显式表示。
4. **机器无关优化**（在 effect 约束下）：常量折叠与传播、DCE、CSE、LICM、内联、代数化简、死 φ 消除、if 转换。
5. **逃逸分析**：判定哪些聚合值/闭包不逃逸（供 L3 决定存储归属）。

**不变量**

- SSA：每个值只定义一次，使用点有支配关系。
- 每条指令带 `Effects`（见 7.1）。
- **不许出现**：`cell`、`bank`、`@counter`、具体 mlog 操作码、具体地址。
- 内存语义只用抽象原语表达：`Alloc(size)`、`Load(place)`、`Store(place, v)`、`Index(base, i)`。

**关键数据结构（示意）**

```kotlin
class MirFunction(
    val defId: DefId,
    val params: Seq<MirValue>,
    val blocks: Seq<MirBlock>,
    val callForm: CallForm,          // NORMAL / FRAME_BASED
    val sccId: Int,                  // 所属递归 SCC，-1 表示非递归
)

class MirBlock(
    val id: BlockId,
    val phis: Seq<Phi>,
    val insts: Seq<MirInst>,
    val terminator: MirTerm,
)

sealed class MirInst {
    val effects: Effects
    data class Const(...) : MirInst()
    data class BinOp(op: MirOp, a: MirValue, b: MirValue) : MirInst()
    data class Compare(op: CmpOp, a: MirValue, b: MirValue) : MirInst()
    data class Select(cond: MirValue, a: MirValue, b: MirValue) : MirInst()
    data class Alloc(size: MirValue, elem: HirType) : MirInst()      // 抽象分配
    data class Load(place: Place) : MirInst()
    data class Store(place: Place, value: MirValue) : MirInst()
    data class FieldGet(base: MirValue, fieldIndex: Int) : MirInst()
    data class MakeStruct(defId: DefId, operands: Seq[MirValue]) : MirInst()
    data class MakeClosure(funcId: Int, captures: Seq[MirValue]) : MirInst()
    data class Call(target: Callee, args: Seq[MirValue], form: CallForm) : MirInst()
}

sealed class MirTerm {
    data class Goto(target: BlockId) : MirTerm()
    data class Branch(cond: MirValue, ifTrue: BlockId, ifFalse: BlockId) : MirTerm()
    data class Switch(scrutinee: MirValue, cases: Seq<Pair<Long, BlockId>>, default: BlockId) : MirTerm()
    data class Return(value: MirValue?) : MirTerm()
    object Unreachable : MirTerm()
}
```

**为什么必须独立**：这是唯一还保留"语言级信息"（聚合值、闭包、类型）且同时具备 CFG 的层。再往下聚合被拆散、闭包被消解，优化就做不了。

### 6.3 L3 — MemIR（存储布局层）

**职责：把"值"变成"位置"。** 这是本文档里最特殊的一层，因为目标机的存储层级与常规机器完全不同（1.3 节）。

1. **聚合值降级**：
   - 小结构体/元组 → **SROA 标量化**（每个字段一个 logic 变量）。判据：字段数 × 访问频次 + 是否被取址 + 是否进数组。
   - 大聚合 / 需要动态下标 / 跨处理器共享 → **装进内存块**，值变成"基址指针"。
   - 枚举 → `(tag, payload...)` 的标量组（tag 是数字；带载荷的变体需要固定布局）。
2. **数组与 Map 布局**：`Array<T>` → 单 cell（≤64）/ 单 bank（≤512）/ 多 bank 拼接；`Map<K,V>` → 具体表示（待定）。
3. **闭包环境布局**：记录 = `[funcId, capture0, capture1, ...]`，放静态记录（不逃逸）或动态分配（逃逸）。
4. **栈帧布局**：为每个递归 SCC 计算帧大小与偏移（见 8.1）。
5. **常量池 / 字符串表 / 跳转表**：决定放变量、放内存块还是内联。
6. **变量表生成**：给每个 SSA 值分配变量名，并标注 `kind`（`TEMP` / `USER` / `ABI_EXPORTED` / `LINK`）。

**核心产出：`AllocPlan`（必须可 dump）**

```kotlin
class AllocPlan(
    val variables: VariableTable,                 // 名字 → kind / 来源 DefId / 是否导出
    val cellChains: Seq<CellChain>,               // 多 bank 拼接的连续空间
    val aggregates: ObjectMap<DefId, StorageKind>,// SCALAR / CELL / BANK_CHAIN / REMOTE
    val constPool: ConstPool,                     // 常量 → 槽位或内联
    val stringTable: StringTable,
    val jumpTables: Seq<JumpTable>,               // 含 L6 才能解析的重定位项
    val frames: Seq<FrameLayout>,                 // 每个递归 SCC 一份
    val stackRegion: Region?,                     // 共享栈区（所有递归 SCC 共用）
    val exports: Seq<ExportedSymbol>,             // 跨处理器 ABI
)
```

**关键算法**

- **SROA**：结构体标量化，注意"是否被取址/进数组/跨处理器"三个逃逸条件。
- **槽位装箱**：多 bank 拼接的容量计算、对齐、碎片。
- **生命周期/区域分析**：决定闭包环境与临时数组能否复用同一块槽位。
- **静态容量校验**：每个 `Array` 的长度 × 元素大小是否放得下声明的内存；不足则编译期报错。

**不变量**

- 每个值有唯一存储位置。
- 所有容量已校验，超过声明的外部内存即报错。
- 不许出现"聚合值"这种抽象：要么是标量组，要么是地址。
- 不许出现具体 mlog 指令。

**为什么必须独立**：`AllocPlan` 是**全局的**（一个数组跨多少 bank、哪个闭包环境复用哪块），而指令选择是**逐函数**的。混在一起会让"换一种布局"变成"重写整个后端"，而且无法做"同一 MIR 的多套布局对比"。

### 6.4 L4 — AMIR（抽象机 IR）

**职责**：把 MemIR 降到一台"理想化的 mlog 机器"上——无限命名寄存器、定长内存、标签、具体操作码。

1. **指令选择**：MIR 算子 → mlog 指令（`op` 系列多数 1:1；`Switch` → 比较链或跳转表；数组访问 → 显式地址计算 + `read`/`write`）。
2. **寻址**：`cell` 没有"基址 + 偏移"寻址，`arr[i]` 必须显式算地址。**常量下标可以省掉乘法**，这是 L3 必须把"索引是否编译期常量"传下来的原因。
3. **out-of-SSA**：φ → move，消解循环中的并行复制。
4. **命名策略**：给变量起最终名字，区分可重命名与 `ABI_EXPORTED`。
5. **peephole**：模式匹配级优化（`set a b` 后紧跟只用一次的 `a` → 直接传播；`op mul x y 1` → 删除）。
6. **fall-through 布局**：重排基本块以消除不必要的 `jump`（P6）。

**不变量**

- 每条 AMIR 指令可 1:1 打印成一条 mlog 文本行。
- 控制流用标签表示，行号未知。
- 无聚合值、无泛型、无闭包抽象。
- 允许存在**重定位项**（`SymbolRef`），供 L6 解析（仅跳转表使用）。

**为什么必须独立**：这是目标机知识的**唯一边界**。所有"mlog 长什么样"的知识收敛在这里，前端与中端完全不需要知道。

### 6.5 L5 — PIR（分区层）

**职责**：因为选择了"自动拆分到多处理器"，这层必须存在，且是**唯一跨分区**的层。

1. **分区**：把 AMIR 函数/基本块分配到多个处理器。
2. **通信插入**：在跨分区调用/共享访问处插入协议（见 8.4）。
3. **共享内存分配**：决定哪些数据放共享 bank、哪些走变量名协议。
4. **时间均衡**：目标函数是 `max(指令数_i / ipt_i)`，不是指令数均分。
5. **同步**：显式屏障/握手，绝不假设共享内存一致。
6. **预算校验**：每个分区 ≤ 1000。

**不变量**

- 每个分区 ≤ 1000 条指令。
- 分区之间只有显式通信边。
- **分区与通信不区分客户端**（R5 / D36）：产物在所有客户端上完全相同，不存在"给某个客户端多插一条同步"的路径。
- 处理器私有状态（`@unit`、`ubind` 计数器、缓冲区）**不跨分区共享**；被搬走的函数若依赖它们，必须在协议里显式传递。

**为什么必须独立**：分区是全局优化（换一种切法，所有分区的指令数都变），与单函数后端正交。混进 L4 会让"同一函数在不同分区下有不同的代码"变成不可维护的状态。

### 6.6 L6 — ASM IR（线性汇编）

**职责**：把控制流固定成文本，把预算算准。**不做标签换行号**——这一步交给游戏。

1. **标签分配与校验**：生成标签名；查重；查"纯数字"（会被误当成行号）；查 `maxJumps = 500` 上限；查**踩空**（标签后必须至少跟一条指令，否则解析成 `length`）。
2. **数据段地址（唯一的数字来源）**：只有跳转表需要数字，且由编译器在发射时自己算（三个方案见 8.2）。控制流本身从不出现数字目标。
3. **预算校验**：`≤ maxInstructions`（1000）。超限必须报出**根因**（哪个函数、哪次内联、哪个数组访问展开贡献了多少条），而不是只报一个数字。
4. **变量名 mangling 落地**：处理与 `@` 环境变量、`@link` 名、关键字的碰撞。
5. **fall-through 的最终确认**：基本块顺序在写文本前定死。

**不变量**

- 与最终文本一一对应。
- **控制流目标一律是标签**，不是数字；只有数据段可能出现数字地址。
- 每条指令的 `Effects` 保留（供调试与后续验证）。

### 6.7 L7 — Emit

- 输出 mlog 文本（一行一条，`#` 注释可选，导入游戏后注释会被清除）。
- 输出 **source map**：`mlog 行 → 源 Span`（见 7.3）。
- 可选输出：分层 dump（`-dump=hir,mir,mem,amir,pir,asm`）、预算报告、分配报告。
- 不做任何决策，只做格式化。

---

## 7. 横切设施

### 7.1 Effect 模型

挂在 `MirInst` 上，一路保留到 L6。

```kotlin
class Effects(
    val reads: EffectSet,      // 读了什么资源
    val writes: EffectSet,     // 写了什么资源
    val kind: EffectKind,      // PURE / VOLATILE / BUFFER / WORLD / CONTROL / HIDDEN
    val orderSensitive: Boolean // 是否对相邻同类指令的顺序敏感（draw/print）
)
```

资源枚举（对应 1.5 节的 7 类）：

```
COUNTER, UNIT, VARIABLE(name), MEMORY(bankId), ENTITY, GLOBAL_TAG,
GRAPHICS_BUFFER, TEXT_BUFFER, RADAR_CACHE, BIND_COUNTER, WAIT_TIMER, NETWORK
```

**两条策略（D10 已定为 A：保序）**

| 策略 | 判定方式 | 收益 | 风险 |
| --- | --- | --- | --- |
| **A. 严格保序**（选定） | pass 顺序遍历，遇非 `PURE` 即切断 CSE/DCE 窗口 | 实现半天，拿到 ~80% 收益 | 无法跨副作用做 LICM |
| **B. Effect 依赖图** | 按 `(reads, writes)` 判可交换性 | 跨副作用重排/合并 | 漏一个隐藏状态就产生静默错误 |

**已定的落地方式（Q2 = 保序）**：IR 第一天就带 `Effects` 字段（结构属性，事后补代价极高），但优化只开策略 A；策略 B 不排期，只保留接口。下列 4 个回归用例在写 effect 分类表时就要建立：

1. 连续两次 `ubind @mono` 不被合并（否则批量控制退化成单控）。
2. `wait 0.1` 不被 DCE（否则节奏错乱）。
3. 循环内 `sensor @time` 不被 LICM 提出（volatile）。
4. `draw color` 与 `draw rect` 不被重排（否则画错）。

### 7.2 代价账本（Cost Ledger）

常规编译器不在每层维护指令数，因为指令数由后端决定。但这里**内联改指令数、SROA 改指令数、内存 vs 变量的选择改指令数、分区改指令数**，所以必须贯穿。

```kotlin
class Budget(
    val limit: Int = 1000,
    var current: Int = 0,
    val history: Seq<BudgetEntry>,   // 每个 pass 的 before/after + 归因
)
```

- 挂在 `CompilerContext` 上，每个 pass 报告 `before/after`。
- 超限时能回答："`inline(f)` +180 条，`layout(A)` +40 条，`partition` +12 条通信"。
- 现有的 `Compiler.PhaseTimer` 是天然的挂载点（时间 + 条数一起报）。

### 7.3 Source Map 与诊断

现有 `SourceMap` / `Span` 解决"源文件 ↔ AST"，还缺"**生成行 ↔ 源 Span**"。

- 在 L6 生成：每条 ASM 指令记录其来源 `Span`（合并自 L1 一路传下来的来源信息）。
- 用途：1000 超限定位、运行时报错定位、调试器（未来的 LSP/编辑器预览）。
- 要求：**注释不占指令**，所以行号映射不能依赖注释。

### 7.4 命名与 ABI

**mangling 规则（建议）**

| 类别 | 前缀 | 可重命名 | 例 |
| --- | --- | --- | --- |
| 用户变量 | 原名 | 否（保可读性） | `hp` |
| 编译器临时 | `__t` | 是 | `__t17` |
| 闭包环境 | `__e` | 是 | `__e3` |
| 递归帧指针 | `__sp` | 否（ABI） | `__sp` |
| 跨处理器导出 | `__x` | **否** | `__x_done` |
| 外部链接 | 玩家名 | **否** | `conveyor1` |
| 标签 | `__L` | 是（但**不能是纯数字**） | `__L12` |

规则：

1. 所有编译器生成名以 `__` 开头，最小化与用户名的碰撞。
2. L6 必须做**碰撞检测**：若用户变量名与链接名同名、或与 `__` 前缀名冲突，报错而不是静默覆盖。
3. `ABI_EXPORTED` 的变量**不得被 out-of-SSA 合并或复制传播消掉**（它们的名字被别的处理器引用）。
4. 绝不生成 `set @time ...` 这类写只读常量的指令（会被静默忽略）。

---

## 8. 关键子系统

### 8.0 三套语法域（先定边界，避免歧义）

| 语法 | 作用域 | 何时求值 | 备注 |
| --- | --- | --- | --- |
| `:` | **类型**（`x: Num`、`x: ?T`、`x: A \| B`） | 编译期 | `Expr.TypeAnnotation`（原名 `Expr.Annotation`），是类型标注，不是装饰器 |
| `@` | **白名单全局量**（`@this`、`@pi`、`@mapw`、`@copper`…） | **运行期** | 只暴露 `GlobalVars` 白名单；`LAccess` 的 `@health` 等**不暴露**，改由 API 字段表达（8.8） |
| `$[...]` / `$![...]` | **属性**（栈深度、目标 profile、inline 提示） | 编译期 | 新增；`$!` 是文件级，`$` 作用于下方元素（8.7） |
| `#` | 注释 | — | Lexer 已占用（所以属性不能用 `#`） |

**四条硬规则**：

1. `@` 只用于**运行期取值**，绝不用作编译期指令。
2. `$` 只用于**编译期元信息**，绝不产生运行期数据。
3. `:` 只用于类型，不承载任何行为。
4. `%` 是取模，颜色写成 `0%RRGGBB`。

**`@` 不能再被复用为编译期指令**，理由：

1. 它必须是运行期取值（`@counter` 读出来是活的数字），而如果 `@depth(200)` 是编译期常量——同一 sigil 承载两种求值时机，读代码的人无法分辨。

详见 8.7。

### 8.1 调用协议与递归（决策 D1：C 方案）

**三种协议**

| 协议 | 调用点开销 | 函数体开销 | 可递归 | 适用 |
| --- | --- | --- | --- | --- |
| `INLINE` | 0 | 函数体 × 调用点数 | — | 小函数、单调用点、热路径 |
| `DIRECT`（无栈） | 2 条（`op add __ra_k @counter 1` + `jump f`；返回 `set @counter __ra_k`） | 0 膨胀 | ✗ | 非递归函数 |
| `FRAME`（栈帧） | ~3 + n 条 | **×3~5 膨胀** | ✓ | 递归 SCC 内的函数 |
| `INDIRECT`（闭包） | ~5–6 条（读 funcId + 查跳转表 + 保存返回地址 + `set @counter`） | 0 膨胀 | 取决于目标 | 闭包调用 |

**返回地址怎么来（关键细节）**：`set` 的源操作数**不是标签**——只有 `jump` 的目标可以是标签。所以 `set __ra_k ret_k` 是**无效写法**（`ret_k` 会被当成一个变量名读，值是 0）。正确做法是靠 `@counter` 自定位：

```
i:    op add __ra_k @counter 1     # 执行期 @counter 已 = i+1，所以 __ra_k = i+2
i+1:  jump f                        # 进函数体
i+2:  <返回点>                      # 函数体末尾用 set @counter __ra_k 回到这里
```

`@counter` 是 `putVar` 注册的**普通变量**（与执行器内部 counter 是同一个 LVar），所以能当 `op` 的操作数读活值。这个技巧让调用协议**完全不依赖行号**，也对手工编辑 mlog 免疫。代价是每个调用点需要一个独立的 `__ra_k`（共享一个会在嵌套调用时被覆盖）。

**为什么 FRAME 是 ×3~5 而不是 +几条**：logic 没有寄存器保存/恢复。递归重入会覆盖同名变量，所以帧内**所有局部变量与临时值都必须放到内存块**，每次访问变成"算地址 + `read`/`write`"。一条 `op add` 会变成 4–6 条。一个 30 条的函数会变成 90–150 条。**在 1000 条上限下这是决定性的**，所以绝不能让所有函数为"可能存在"的递归买单。

**SCC 判定**

1. 在 L2 构建调用图（含闭包调用边，保守连到所有可能的被调者）。
2. Tarjan 求 SCC；`size > 1` 或存在自环的 SCC = **递归 SCC**。
3. 递归 SCC 内的函数标记 `FRAME_BASED`；其余 `DIRECT` 或 `INLINE`。
4. 跨 SCC 的调用：调用者若在 `FRAME` 里，自己已在内存中，安全；调用者若在 `DIRECT` 里，它的变量是全局命名的，被调者不会碰它们（被调者只用帧 + 自己的唯一命名临时），所以也安全。**唯一共享的寄存器是 `__sp`**——返回地址按调用点分开（见上），所以不会互相覆盖。

**帧布局**

```
slot 0        : 返回地址
slot 1..n     : 参数
slot n+1..    : 局部变量与临时值（SSA 值一一对应）
```

**共享栈区**：所有递归 SCC 共用一个 `__sp` 与一段连续栈区（而不是每个 SCC 各一块），避免碎片、简化 sp 管理。代价是不同帧大小混排，但地址计算仍是 `__sp + offset`。

**深度与外部内存（决策 D12）**

开发者声明需要的递归深度（语法见 8.7：`$![stackDepth = 200]`），编译器反推需要多少外部内存：

```
帧大小 F      = 1（返回地址） + 参数数 + 局部/临时槽数（按 SSA 值数对齐）
所需槽数 S    = D × F
所需 bank 数  = ceil(S / 512)
所需 cell 数  = ceil(S / 64)
```

反向也支持：开发者声明 `stack = 2 bank`，编译器算出 `D_max = floor(1024 / F)` 并**在编译期报告给用户**。

- 默认行为：**静态计算 + 编译期告警**（不插运行时检查）。
- 可选：`$![stackDepthChecked]` → 插 2 条运行时检查（`op greaterThanEq __t __sp __limit` + `jump overflow`），换"不会静默踩坏内存"。
- 若声明的内存不足 → **编译期报错**，并给出"需要 X 个 bank / 你声明了 Y 个"的明确信息。

**尾调用**：`DIRECT` 协议下尾调用只需 `jump`，**天然支持无限深尾递归**，不需要占栈。所以"深度"这个问题对尾递归不存在——这也是 C 方案的一个免费红利。

### 8.2 闭包（决策 D2：B 默认 + A 优化）

**表示**

闭包值 = **内存块中的一条记录**，逻辑变量持有它的基址：

```
record := [funcId, env0, env1, ...]
```

为什么是"记录 + 指针"而不是"两个逻辑值"：logic 变量只能存一个值，`(funcId, env)` 二元组要么打包成数字（脆弱），要么进内存。选后者。

**创建**

| 场景 | 成本 | 说明 |
| --- | --- | --- |
| 不逃逸 + 循环外（`A` 优化） | 0 | 内联/拆解，完全消失 |
| 不逃逸 + 循环内 | n+1 | 用**静态记录**（每个创建点固定一块），零分配 |
| 逃逸 | n+2~n+3 | 动态分配一条记录，需要区域/生命周期规则 |

**捕获语义（必须定死）**：**按值快照**。logic 变量是值语义，闭包创建时把捕获值拷进记录。需要引用语义时，必须**显式捕获内存块基址**（两种不同的捕获语法），而不是靠隐式规则——否则用户永远猜不到闭包看到的是哪个时间点的值。

**调用**

1. 从记录读 `funcId`（1 条）。
2. 取函数入口地址：查表（2–3 条）或走分派链（见下）。
3. 保存返回地址 + 跳过去（2 条）。

**间接调用怎么拿到"地址"（重要分层细节）**

`jump` 支持标签，但 `set @counter` 只吃**数字**——所以间接调用必须有办法把 `funcId` 变成可跳转的目标。三种做法：

| 方案 | 一次性成本 | 每次调用 | 手工改 mlog 后仍正确 | 备注 |
| --- | --- | --- | --- | --- |
| **A. 发射期算地址**（默认） | 0 | 查表 2–3 + 跳转 2 | ✗ 表项会失配 | 只有数据段用数字，控制流仍是标签；最简单最省 |
| **B. 共享分派链** | 2N 条（N = 闭包数） | 2 条（跳分派器） | ✓ | 全标签、零数字；N 大时初始化段膨胀 |
| **C. 运行时自建表** | 2N+3 条 | 同 A | ✓ 自校准 | 启动时用 `@counter` 记录各函数入口；注意执行期 `@counter` 已指向**下一条**，要减 1 |

**默认选 A**：编译器在发射时本来就知道每个标签的最终行号，没必要让运行时再算一遍。只有"生成物会被手工编辑"的诉求变强时，才值得为 B/C 付初始化成本。

> 选 A 后，**跳转表项是唯一需要"重定位"的东西**：L3/L4 里它们是符号引用，L6 发射时算成行号。这也正是 6.6 只保留"数据段地址"这一项数字工作的原因。

**跨处理器限制（v1）**：闭包对象**禁止跨分区**。因为 `funcId` 是各处理器自己编译期的编号，跨处理器不通用。若将来要支持，需要在分区时建立"跨处理器函数编号表"，成本高、收益低。

### 8.3 存储分配与布局（决策 D6）

**语言暴露 `Array` / `Map`，编译器映射到 cell/bank。**

| 类型 | 大小 | 存储 |
| --- | --- | --- |
| `Array<T>`，长度 ≤ 64 | 小 | 单 Cell |
| 长度 ≤ 512 | 中 | 单 Bank |
| 长度 > 512 | 大 | **多 bank 拼接**（容量 = bank 数 × 512） |
| 长度是编译期常量且很小 | 极小 | **标量化成一组变量**（零地址计算） |
| `Map<K,V>` | 待定 | 待定（开放寻址 / 线性扫描） |

**多 bank 拼接**：`bankChain = [b0, b1, ...]`，`read(bankChain, i)` 需要先算 `bankIndex = i / 512`、`offset = i % 512`，再用分支选择 bank。**每次动态下标访问多 2–4 条指令**，所以布局层要把"索引是否常量"传下去，常量下标直接落到具体 bank、零额外开销。

**SROA vs 装箱的判据**（按优先级）：

1. 被取址 / 进数组 / 跨处理器 → 必须装箱。
2. 字段数 ≤ 阈值（建议 4）且访问次数 > 1 → 标量化。
3. 字段数多或只在构造/解构处整体使用 → 装箱。

**方向性提醒（P2）**：把值搬进内存**省的是变量（本来免费），费的是指令**。所以默认不搬。这个判断会决定 90% 的程序能否塞进 1000 条。

### 8.4 分区与通信（决策 D4）

**输入**：AMIR 全程序、`target profile` 列表（来自 `extern` 声明）、调用图、链接拓扑。

**目标函数**：`min max_i(指令数_i / ipt_i)`，约束 `指令数_i ≤ 1000`，加上通信成本。

**为什么不能按指令数均分**：`ipt` 从 2 到 1000 差 500 倍。500 条指令放 `MICRO` 要 250 tick，放 `WORLD` 只要 0.5 tick。不均衡直接变成玩家可见的帧差 bug。

**算法**

1. 以调用图 SCC 为原子单位（一个函数和它必然同置的被调者不可拆）。
2. 贪心/多路划分（Kernighan-Lin 变体），权重 = `指令数 / ipt`，割边成本 = 通信指令数。
3. 后处理：合并"通信成本 > 拆分收益"的分区（**能不分就不分**）。
4. 校验：每分区 ≤ 1000；特权指令只在 `WORLD`。

**四种通信介质**

| 介质 | 成本 | 延迟 | 适合 |
| --- | --- | --- | --- |
| **共享 cell/bank**（两处理器链接同一建筑） | 1–2 条 `read`/`write` | 同 tick（看执行顺序） | 大数据、数组、共享状态 —— **首选** |
| `read/write @this "名字"` | 2–3 条 | 1 tick 帧差 | 少量标量、控制信号、对象引用 |
| 全局 flag（仅 `WORLD`） | 1–2 条 | 同 tick | `WORLD` 之间的轻量信号 |
| 单位 `flag` | 1–2 条 | 长期 | 单位级元数据 |

**远程调用协议（粗略）**

```
调用方：写参数到共享内存/对方变量 → 置 request=1 → 轮询 done
被调方：轮询 request → 读参数 → 执行 → 写结果 → 置 done=1 → request=0
```

一次远程调用约 6–10 条指令 + 若干 tick 延迟。**所以只能粗粒度切分**（调用整段例程，不能每次循环迭代都远程调用）。这反过来约束了分区算法：只在"粗边界"（函数调用级）切开。

**不区分客户端（R5 / D36）**：分区、通信与同步**一律不建模客户端差异**。逻辑在每个客户端上各自独立执行（1.6），产物只有一份、静态且所有客户端相同，所以"针对某个客户端加一条通信"没有语义落点。由此：

- 分区算法的输入里**没有**"客户端"这个维度，`ProcessorUnit` / `CommEdge` 也不带客户端字段；
- `@client*`（`@clientName` 等）按 volatile 全局量处理（7.1），**不得**被常量折叠、CSE 或 LICM 提出循环；
- 需要跨客户端一致的状态，由逻辑自己写进会被同步的建筑，延迟与冲突属于作者的语义责任，编译器不补偿。

### 8.5 外部链接声明（决策 D3：`extern` 关键字）

`use` 保持只做模块导入（`use a.b`、`use a.*`、`use a.**`、`use a.{x,y}`）。外部链接改用**独立关键字 `extern`**（Q9 已定）：

```mlx
use a.b.*                           # 模块导入

extern conveyor1                    # 外部链接：按玩家起的名字引用
extern bank1: Bank                  # 外部链接：内存建筑（容量运行时可读）
extern cpu2: Processor<Hyper>       # 外部链接：参与分区的处理器
extern display1: Display            # 外部链接：显示屏
```

规则：

1. `extern X` / `extern X: Type` 中的 `X` 是**玩家在游戏里给建筑起的名字**，编译期作为不透明符号，运行期由游戏解析成 `@link` 名字。
2. 名字**不可重命名、不可优化掉**；与用户变量名同在一个命名空间且**链接优先**（见 1.7），所以必须做碰撞检测（见 7.4）。
3. `Processor<T>` 声明参与分区；未声明的处理器不参与。
4. **容量不在编译期写死**：`Bank`/`Cell` 只是"这是个内存建筑"的类型约束，真实容量在运行期用 `sensor mem @memoryCapacity` 读取（默认 32，cell 64 / bank 512 / world-cell 512）。L3 的静态校验按"最大可能容量"给**警告**，运行期再做兜底检查。
5. 未声明的链接在代码中被引用 → **编译期报错**（而不是运行期静默变 `null`）。
6. `use` 与 `extern` 不会解析冲突：前者是路径形式（`.`/`*`/`{}`），后者是"标识符 + 可选类型注解"。

### 8.6 栈深度与外部内存估算（决策 D12）

这是 D1 与 D6 的交汇点，值得单独列。

**用户视角**

```mlx
extern bank1: Bank
extern bank2: Bank
$![stackDepth = 200]      # 我预计最深递归 200 层
```

**编译器输出**

```
栈帧：f 需要 4 槽，g 需要 6 槽，共享栈区最大帧 6 槽
1000 槽可用（2 bank）→ 最大深度 = 1000 / 6 = 166
⚠️ 声明的深度 200 超过可用容量 166，需要 3 个 bank
```

**反向用法**：只声明内存、不声明深度 → 编译器算出 `D_max` 并**作为一条编译期信息报告**（不是错误，除非开了 `$![stackDepthChecked]`）。

### 8.7 属性（`$[...]` / `$![...]`）

编译期元信息用 **Rust 风格属性**，`$` 作前缀：`#` 是注释、`@` 是运行期全局量（见 8.0），`$` 是唯一干净的 sigil。

```mlx
$![stackDepthChecked stackDepth=100]      # 文件级，必须出现在首个元素之前

$[inline]
fn fastPath(x: Num) -> Num { ... }

$[inline always]
fn hot(x: Num) -> Num { ... }
```

**语法**

```
attribute := '$' '!'? '[' attrItem* ']'
attrItem  := IDENT ('=' constExpr)?
```

- `$![...]` = **inner / 文件级**：作用于整个文件（等价于原 `pragma`），位置必须在任何顶层元素之前。
- `$[...]` = **outer / 元素级**：作用于**紧随其后的一个顶层元素**（`fn` / `struct` / `enum` / `const`）。v1 **不支持语句级属性**（块内 `$[..]`），留到有真实需求再开。
- 条目用空白分隔；`key=value` 的值必须是编译期常量；裸名（`stackDepthChecked`）等价于 `= true`。

**已知属性（v1）**

| 属性 | 级别 | 值 | 含义 |
| --- | --- | --- | --- |
| `stackDepth` | inner | `Int` | 期望支持的递归深度 |
| `stackDepthChecked` | inner | `Bool` | 插运行时栈溢出检查（2 条指令/递归入口） |
| `target` | inner | profile 名 | 目标处理器，可被 CLI 覆盖 |
| `inline` | outer（`fn`） | `always` / `never` / 空 | 覆盖内联代价模型 |

**规则**

1. **未知属性名 → 报错**并给候选名（logic 的静默失败已经够多，不要沉默）。
2. 同名重复 → 后者覆盖并给 warning；inner 与 outer 分开判重。
3. 值必须是编译期常量，不接受变量。
4. 属性只影响**代码生成**，不改语义；因此 `target` 可被命令行覆盖。
5. **v1 只支持上表**；扩展属性必须先改本表再写实现，避免语法先于语义冻结。
6. AST 上属性挂在**元素**上（`Stmt` 增加 `attrs: Seq<Attribute>`），**不引入新语句**；文件级属性挂在 `Stmt.Program` 上。词法上需要新增 `$`（`DOLLAR`），`!` 与 `[` 已有。

**与类型标注的关系**：`Expr.TypeAnnotation` 是**类型标注**（`x: Num` 的 `: Num`，以及 `?T` / `A | B`），属于 8.0 的"类型"域，与属性无关。文档里不再用"注解"一词指代这两者。

### 8.8 `@` 命名空间：白名单 + API 封装

**问题**：mlog 的 `@` 是一个大杂烩——`GlobalVars.init()` 把**全局量、content、LAccess 传感器、对齐常量、颜色、音效**全都注册进同一个 `@xxx` 表。直接暴露 `@` 等于把游戏内部命名空间泄漏给用户。

**策略：只暴露白名单，其余封装成 API。**

#### 暴露（`@` 直接可用，全部只读）

| 类别 | 成员 |
| --- | --- |
| 处理器自身 | `@this` `@thisx` `@thisy` `@links` `@ipt` |
| 数学常量 | `@pi` `@e` `@degToRad` `@radToDeg` |
| 时间 | `@time` `@tick` `@second` `@minute` `@waveNumber` `@waveTime` |
| 地图 | `@mapw` `@maph` |
| 网络 | `@server` `@client` |
| 客户端 | `@clientLocale` `@clientUnit` `@clientName` `@clientTeam` `@clientMobile` `@clientMusicPlaying` `@clientCurrentMusic` |
| 音效 | `@sfx-<name>` |
| content | `@<item>` `@<liquid>` `@<block>` `@<unit>` `@<team>` `@<weather>` `@status-<effect>` |
| 计数 | `@blockCount` `@unitCount` `@itemCount` `@liquidCount` |

**明确不暴露（连同上一版曾列过的）**：

- `@ctrlProcessor` / `@ctrlPlayer` / `@ctrlCommand`：不让用户处理裸整数，改由 `Unit.controller` 字段返回 **`Controller` 枚举**（`None` / `Processor` / `Player` / `Command`），编译器负责把枚举映射回 1/2/3。
- `@color<Name>`：颜色已有 `0%RRGGBB` / `0%Name` 字面量语法，不需要第二套入口。

> `@client*` 系列是**故意不同步**的（见 1.6）：用到它就意味着不同客户端会得到不同结果。编译器不得把它当常量或纯函数处理（`@clientName` 每次都是 volatile）。

#### 不暴露（封装成 API）

| 被隐藏的 | 替代形式 |
| --- | --- |
| `LAccess` 传感器（`@health` `@x` `@dead` `@enabled` `@totalItems` …） | **对象字段**：`unit.health`、`building.enabled`，由编译器降到 `sensor` |
| `@counter` | 不暴露：控制流寄存器，用户不该直接写 |
| `@unit` | 不暴露：由 `ubind` 语义管理的隐式状态 |
| `@wait` | 不暴露：`wait` 的内部绑定变量 |
| 对齐常量（`@center` …） | 封装成 `Align` 枚举 |

**字段化的四个理由**：① 类型化——`unit.health` 能检查接收者，`@health` 写错只能运行期拿 null；② 可发现性——IDE 按类型补全，而不是甩一个两百项的 `@` 表；③ 解耦——游戏改 `LAccess` 命名只改映射表，用户代码不动；④ 同一属性在不同类型上语义不同（`@x`/`@y` 在 Unit 与 Building 上都有），可以按类型分别定义与检查。

**R9 决策：字段访问完全取代 `sensor`，不留逃生口。**

`LAccess` 的每一项都必须出现在某个类型的字段表里，语言**不提供**直接写 `sensor` 的语法。理由：

1. 留逃生口等于留一条绕过类型检查的后门，字段表会永远停留在"常用集"；
2. `sensor` 的第三个参数是运行期值（可以是变量），这会让 DCE/CSE 无法判断读的是哪个属性；
3. 字段是编译期常量属性名，effect 模型能精确标 `R(ENTITY)` 甚至按属性细分。

**代价**：字段表要覆盖完整，否则用户无路可走。这是有意的约束——它把"游戏加了新 `LAccess`"变成编译器的待办，而不是用户的死路。

**字段 → 指令的降级**：`u.health` → `sensor __t u @health`（1 条）。字段读标 `R(ENTITY)`；`@time`/`@tick`/`@client*` 这类走 volatile 标记（7.1）。

**object 字段要带可空性**：`getLink(i)` 越界返回 null、`sensor @type` 取不到返回 null、`unit.target` 可能为空——所以字段类型大量是 `?Unit` / `?Building` / `?Content`（即 `Option<Unit>` 等）。**这正是"可空"必须对任意类型成立、而不能只是"数字可空"标志位的原因**——也是 `Option<T>` 选型的前提。

**不要暴露 `@` 的另一层理由**：`@` 名字里既有 content（`@copper`）又有传感器（`@health`），它们**在同一个运行期命名空间**里。若原样暴露，用户写 `@health` 却想读单位血量时，编译器无法从语法上区分"这是传感器还是 content"，只能靠类型——那还不如直接给字段。

---

### 8.9 可空消解运算符 `??`

**语法**：`a ?? b`，右结合，优先级低于比较、高于赋值。

**语义**：`a: Option<T>`、`b: T` → 结果 `T`。`a` 为 `Option.Null` 时取 `b`，否则取载荷（零 tag 表示下 `Some(x)` 就是 `x` 本身）。

**代码生成（典型情形）**：当 RHS 无需计算时（见下），是一条 `select`，无分支、无新基本块：

```
select __r strictEqual a null b a
```

**为什么需要它，而不是只用 `match`**

| 写法 | 生成 | 指令数 |
| --- | --- | --- |
| `match a { Some(x) => x, Null => 0 }` | 比较 + 条件跳转 + 汇合 | 2–3 |
| `unwrapOr(a, 0)` | 调用协议（返回地址 + 跳转） | 3–5 |
| **`a ?? 0`** | `select` | **1**（无分支） |
| `if (a === null) 0 else a` | 比较 + 分支 | 2–3 |

`select` 是这个目标机上**唯一的无分支二选一指令**，而 `??` 就是它的直译。热点路径上 1 条 vs 3 条是实打实的差距。

**求值语义与代码生成（R13 已定）**：`??` 默认**短路**（`b` 只在 `a` 为空时求值），与 C# `??`、Kotlin `?:`、Swift `??`、JS `??` 一致。但代码生成取决于 **RHS 是否"无需计算"**：

| RHS 形态 | 生成 | 指令数 |
| --- | --- | --- |
| 字面量（数字 / 字符串 / `null` / 颜色） | `select` | 1 |
| **单个变量**（局部、形参、已算好的临时量） | `select` | 1 |
| 编译期折叠后的常量表达式 | `select` | 1 |
| 其它一切：字段读（`sensor`）、下标读（`read`）、函数调用、未折叠的算术 | 比较 + 条件跳转 | 2–3 |

判据是**语法 + 常量折叠**，不做"纯函数"证明。理由：

- `select` **无条件求值两个操作数**，RHS 只要有计算，就会在"其实不需要"的路径上白付一次；
- 只有"已经在一个变量里 / 本身就是常量"能保证**零额外成本且无副作用**，且这个判据可以纯靠 AST 判定，不需要 effect 分析；
- 字段读虽然无副作用，但要付一条 `sensor`，所以不在此列。

**`@time` 这类全局量算"单个变量"**：它们本身就是可用的操作数，读它们既不生成指令也没有副作用，所以 `select` 与分支的结果、成本都相同，可以直接走 `select`。真正要排除的是"必须先生成指令才能拿到值"的 RHS。

**限制**

- 只接受 `Option<T> ?? T`；**不做** `Option<T> ?? Option<T>`（那会掩盖"忘了处理空"的错误）；
- `a ?? b ?? c` 按右结合展开成两条 `select`；
- RHS 若为 `Option.Null` 属于类型错误（`Option<T>` 不是 `T`）。

**它不是新机制**：`a ?? b` 等价于 `match a { Option.Null => b, Option.Some(x) => x }`，只是把唯一能降到单条指令的形态固化成语法。若不想支持，删掉它对语义没有任何损失，只是热点路径要多付 1–2 条指令。

### 8.10 非空不变式（R15）

`Option<T>` 用 null 当 niche，所以整套可空模型的正确性全押在一条不变式上：

> **非 `Option` 的表达式，运行期不是 null。**

这条不变式要分两级，因为数值和对象的处境根本不同。

#### L1：对象类型必须永不为 null

适用于 `Unit` / `Building` / `Content` / `Str` / struct / enum。

做法是**把所有 null 源都挡进 `Option<T>`**：

| null 源 | 规定 |
| --- | --- |
| `sensor` 类字段（`unit.target`、`building.config`、`@type`） | 字段类型写 `Option<T>` |
| `read`（内存块 / 远端处理器变量） | 返回 `Option<T>` |
| `getLink(i)` 越界 | `Option<Building>` |
| `@unit`（未 `ubind`）、`@clientUnit`（无玩家） | `Option<Unit>` |
| `null` 字面量本身 | 类型是 `Option<α>`，**无法**赋给非 Option 类型 |
| 未初始化的局部变量 | definite assignment 保证不可读 |
| 函数落空返回 | 非 Option 返回类型要求**所有路径都 return**（definite return） |
| `extern` 链接不存在 / 已被摧毁 | **入口处一次性非空断言**（每项 2 条），失败跳错误标签 |
| 对象数组的未写入槽位 | `Array<T>`（T 为对象）的下标读取返回 `Option<T>` |

三个判断点：

1. **`extern` 不返回 `Option`，而是启动时断言。** 否则每个使用点都要解包，成本远高于一次检查。这也把"链接没连上"从"每处都可能空"变成"入口处一个明确错误"。
2. **对象数组与数值数组不对称。** 数值数组未写槽是 `0`（合法 `Num`），对象数组未写槽是 null，所以**对象数组读 `Option<T>`、数值数组直接读 `T`**。
3. **内存块的对象槽初始是数字 0，不是 null。** `MemoryBuild` 把 `objectMemory` 全填 `sentinel`，读出来走 `numberMemory` → `0`。所以对象数组必须在**分配时写满 null**（N 条 `write`），否则会读到类型错乱的 0。这笔成本在 `Array` 初始化里一次付清。

#### L2：数值类型的 null 只来自非有限结果

`Num` / `Int` **做不到**严格非空：`setnum` 会把 `Inf` / `NaN` 归一化成 null，所以**任何浮点溢出都会让数值变成 null**（`1e308 * 10`）。不插检查就消不掉。

已知漏洞（R8，暂不修）：

- 除零已被类型分型挡住（D21）；
- 溢出无法静态证明（需要区间分析），故保留为运行时风险。

但它的实际影响很小，因为 `num()` 把 null 读成 `0`——**null 在算术里等价于 0**。只在三个地方可观察：

1. `x === null` 为真；
2. `print x` 显示 `null`；
3. `Some(x)` 塌陷成 `Null`——语义上可解释为"没有有效值"，属于可接受行为。

#### 执行机制（三个 pass）

| 机制 | 所在 pass | 作用 |
| --- | --- | --- |
| 字面量类型 | `TYPE_INFERENCE` | `null : Option<α>`，赋给非 Option 即类型错误 |
| definite assignment | `DATAFLOW` | `let x: T` 必须先赋值；禁止读未初始化变量 |
| definite return | `EXHAUSTIVENESS` 或 `DATAFLOW` | 非 Option 返回类型的所有路径必须 `return` |

#### 自检

`$![debug]` 模式下可在 `Some(x)` 处插一条空检查（对象臂 2 条指令：`op add` + `strictEqual`），捕获违反 L1 的代码生成 bug；release 不插。

---

## 9. 与现有代码的接缝（决策 D8）

### 9.1 PassId 顺序

```
PARSING
  → [MACRO_EXPAND / COMPTIME]        # 待定，AST 级
  → RESOLUTION                        # 已完成：AST + 作用域 / DefId
  → DESUGAR                           # ✅ M0：AST → HirProgram
  → TYPE_INFERENCE                    # ✅ M0：在 HIR 上跑
  → EXHAUSTIVENESS     (迁移)         # 在 HIR 上跑
  → MONOMORPHIZE       (新)           # 泛型消解
  → MIR_BUILD          (新)           # CFG + SSA + effect
  → MIR_OPT            (新)           # 优化流水
  → DATAFLOW / BORROWCK (迁移)        # 从 HIR 挪到 MIR（需要 CFG）
  → LAYOUT             (新)           # MemIR 构建 + AllocPlan
  → ISEL               (新)           # AMIR
  → AMIR_OPT           (新)           # peephole + fall-through
  → PARTITION          (新)           # PIR
  → ASM_LAYOUT         (新)           # L6
  → EMIT               (新)
```

**注意现有顺序的问题**：现在的 `PassId` 里 `DATAFLOW` 在 `EXHAUSTIVENESS` 之后但在同层。确定性赋值与借用检查都**需要 CFG**，应该挪到 MIR 上；`EXHAUSTIVENESS` 只需要类型信息，留在 HIR。M0 中 `EXHAUSTIVENESS` 的检查仍嵌在 `TYPE_INFERENCE` 求解之后（见 6.1「当前落地」），独立 pass 迁移另行安排。

### 9.2 目录划分

```
src/compiler/
├── ast/                    # 现状保留（语法层）
├── core/                   # 现状保留（token/type/symbol/span/pass）
├── ir/
│   ├── hir/                # L1 HirProgram / HirFunction / HirType
│   ├── mir/                # L2 MirFunction / MirBlock / MirInst / Effects
│   ├── mem/                # L3 MemProgram / AllocPlan / CellChain / FrameLayout
│   ├── amir/               # L4 AmirFunction / AmirInst / Label / SymbolRef
│   ├── pir/                # L5 PartitionPlan / ProcessorUnit / CommEdge
│   └── asm/                # L6 AsmUnit / AsmInstr / LineMap
├── passes/                 # 各 pass（现有沿用，新增按层命名）
├── emit/                   # L7 文本输出 + source map
└── pipeline/               # 现有 Pipeline / PhaseTimer
```

**IR 是数据结构，pass 是变换**，两者分目录（现有 `ast/` 与 `passes/` 的分法正确，继续沿用）。

### 9.3 Pipeline 升级

现状：`pipeline.run(sourceFile, context)` → `Stmt`，按文件循环。

问题：L2 之后需要**全程序视角**（调用图、SCC、跨文件内联、分区）。

建议：

```kotlin
// 阶段 1：逐文件
val units: Seq<HirProgram> = files.map { parseAndDesugar(it) }

// 阶段 2：合并为全程序
val program: HirProgram = merge(units)

// 阶段 3：全程序下降
val mir: MirProgram = mirBuild(program)
...
```

`Pipeline<I, O>` 的 `then` 已经是泛型的，能承载任意类型变化；真正要改的是 `Compiler.compile()` 的"按文件循环"结构。

### 9.4 配置项扩展

现有 `CompilerConfig(mode, optimize, target)` 需要扩展：

```kotlin
data class CompilerConfig(
    val mode: CompilationMode = CompilationMode.ALL,
    val optimize: Int = 0,
    val profile: TargetProfile = TargetProfile.LOGIC,   // 默认目标
    val stackDepth: Int? = null,                        // $![stackDepth] 的等价物
    val maxInstructions: Int = 1000,
    val autoPartition: Boolean = true,
    val budgetReport: Boolean = false,
    val dumpLayers: Set<LayerKind> = emptySet(),        // hir/mir/mem/amir/pir/asm
    val emitSourceMap: Boolean = true,
)
```

---

## 10. 里程碑

| 阶段 | 内容 | 验收 |
| --- | --- | --- |
| **M0 ✅** | HIR 定义 + AST→HIR + 类型推断迁移 | 现有测试全绿，`-dump=hir` 可读 |
| **M1** | MIR 构建（CFG/SSA）+ ISEL（`op`/`jump`/`set`）+ Emit | 纯函数程序（无聚合、无闭包）产出可运行 mlog |
| **M2** | MemIR：结构体 SROA、数组→单 bank、常量池、预算账本、source map | 超限能定位到函数；结构体程序正确 |
| **M3** | 调用协议 `DIRECT` + 尾调用 + 闭包 B（非逃逸静态记录） | 高阶函数、闭包传参正确 |
| **M4** | 递归 SCC + 栈帧 + 深度/外部内存估算 | 递归程序正确；深度报告准确 |
| **M5** | 多 bank 拼接、逃逸闭包、生命周期 | 大数组、逃逸闭包不泄漏槽位 |
| **M6** | PIR 分区 + 通信 | 两处理器协同程序正确；时间均衡 |
| **M7** | 宏 / comptime：先 A（值级 comptime），后 D（卫生语法宏） | 常量求值、常量表、常量字符串拼接可用；语法宏不与调用方变量名冲突 |

**建议的并行度**：M0–M1 单人主线；M2 的 source map 与预算账本可以独立开发（不依赖 M1 完成）。

**M0 落地记录**：HIR 位于 `ir/hir/`，下降位于 `passes/desugar/`，类型推断在 `HirProgram` 上运行并
把终态类型写回 `HirExpr.type`；现有语义/解析/诊断测试全部通过，新增 `test/hir/HirTest.kt` 覆盖
`use` 丢弃、循环归一化、HIR 表达式类型与 dump。M0 的过渡状态见 6.1「当前落地（M0）」。

---

## 11. 决策与待定

### 11.1 已定

| # | 问题 | 结论 |
| --- | --- | --- |
| Q1 | 宏模型 | 先做值级 comptime（A），语法宏后置并取卫生语义（D）；与编译期常量、函数内联、泛型单态化共同覆盖代码生成 |
| Q2 | effect 优化策略 | **保序**，不做依赖图重排 |
| Q3 | `Map` 表示 | 先只支持小规模、键为数字，线性扫描 |
| Q4 | 字符串操作集 | 先只支持 `print`/比较/拼接（拼接机制待细化） |
| Q5 | 整数 vs 浮点 | 语言层**区分** `Int` 与 `Num`，底层都是 double |
| Q6 | 分区是否 v1 就做 | 后置到 M6，但 `AllocPlan`/`Budget` 预留字段 |
| Q7 | 内联阈值 | 先设"函数体 ≤ 20 条且调用点 ≤ 3"，需实测调整 |
| Q8 | 命名冲突 | 报错，不自动改名 |
| Q9 | 外部链接语法 | 独立关键字 `extern`，不复用 `use` |
| R1 | 除法/溢出/转换 | `Int / Int` → `div`；除数可证非零 → `Num`，否则 `?Num`；`Num → Int` 用 `floor` |
| R2 | 字符串拼接 | **仅编译期常量拼接**——`@textBuffer` 不可读，运行期没有拼接能力 |
| R4 | 编译期元信息语法 | **属性**：`$[...]` 元素级、`$![...]` 文件级，取代 `pragma` |
| R6 | `@` 暴露范围 | 只暴露 `GlobalVars` 白名单；`LAccess` 走 API 字段（8.8） |
| R7 | `?Num` 的收窄范围 | 只对"局部变量 + `if (x === null) else`"生效，暂不扩展 |
| R8 | 溢出残余 | 不做数值范围分析；`Num` 的承诺只是"不会因除零为 null"，其余保持运行时性质 |
| R9 | `LAccess` 暴露方式 | **完全由字段取代 `sensor`**，不留逃生口；字段表必须完整 |
| R11 | 常量除零 | `1 / 0` 两端是常量时：warning + 折成 `null`（不报错） |
| R10 | `?Int` 是否独立 | **独立**：`//` 返回 `?Int`；索引与地址**不强制 `Int`**（贴合 `numi()` 截断，零额外指令） |
| R13 | `??` 的代码生成判据 | **只有 RHS「无需计算」才用 `select`**：字面量 / 单个变量 / 已折叠的常量；其余走分支保短路。判据是语法 + 常量折叠，不做纯函数证明 |
| R14 | 嵌套 `Option<Option<T>>` | **报错**，不给"强制加 tag"的逃生口；诊断建议改用带显式 tag 的手写枚举 |
| R15 | 非空不变式 | 采纳 8.10：L1 对象类型可保证、L2 数值类型保留溢出漏洞；靠 definite assignment + definite return |
| R16 | `Option` 的注册方式 | 采纳：`Option` 注册为 builtin，`null` 的字面量类型为 `Option<α>` |
| R5 | 分区层是否建模客户端差异 | **不建模**：产物对所有客户端相同，不按客户端拆分区/插通信；`@client*` 只按 volatile 处理 |
| R3 | 宏的卫生性与跨文件能力 | **值级 comptime 先行；语法宏后置并取卫生语义**：宏引入标识符自动改名、调用点传入标识符保持调用方作用域；宏定义随模块 `use` 导出，展开结果带定义/调用双 span；详见 11.4 |

### 11.2 仍待定

无。原 R3（宏的卫生性与跨文件能力）已于 v0.16 定案，见 11.1 与 11.4。

### 11.3 实现任务（已落地：R12）

`R12 = Option<T> 落地面`，按依赖顺序拆成六步。**状态：1–5 已实现，第 6 步的降级部分随 L3 一起做。**

| # | 文件 | 改动 | 状态 |
| --- | --- | --- | --- |
| 1 | `Parser.kt` | 抽出 `typeExpr()`（`?` 前缀 + typeAtom），供 `annotation()`、返回值位置与 `generics()` 共用；`?T` 直接产出 `Identifier("Option", generics = [T])`，不再塞 `Identifier("Null")`；联合记号（`|`）一律报 `diag.union-not-supported` | ✅ |
| 2 | `BuiltinType.kt` | 删 `Null`；增 `Option`（`Con("Option")`）与 `optionOf(α)`、变体名常量；`TokenType.NULL` 不再映射到 `Null`（返回 `Unknown`，由推断器专门处理） | ✅ |
| 3 | `Resolver.kt` | prelude 移除 `Null`、注册 `Option`（枚举符号 + `Null`/`Some` 变体 + 变体表）；`x: Null` 报 `diag.null-is-variant` | ✅ |
| 4 | `TypeInferencer.kt` | `null` 字面量类型 → `Option<α>`；`Option` 的枚举/变体类型由 DESUGAR 合成的 HIR prelude 走统一的 `analyzeEnumStmt`；`annotationToType` 的 `>1 variant` 分支退化为防御性断言；`?: BuiltinType.Null` fallback → `Unknown`；写出来的嵌套 `Option<Option<T>>` 报 `diag.nested-option` | ✅ |
| 5 | `Pattern.kt` + `ExhaustivenessChecker.kt` | 新增 `Pattern.Null`：`null` 模式要求被匹配值是 `Option<α>`，并归一化成 `Option.Null` 计入覆盖 | ✅ |
| 6 | L3 布局 | null-niche 降级：`Option<T>` 的 `Null` → `null`、`Some(x)` → `x`；`Option<Option<T>>` 报错 | 🟡 写出来的嵌套已在第 4 步报错；**降级本身等 L3 存在后实现**（当前代码还没有 MemIR） |

验收：`fn f(x: ?Num) -> ?Num`、`Array<?Unit>`、`match o { null => …, Option.Some(v) => … }` 三条都能编译；`x: Null`、`A | B`、`Option<Option<Num>>` 三条都报错。

对应测试：`mlogix/test/semantics/OptionTest.kt`（验收正反例）＋ `MatchTest`（`null` 模式/穷尽性/不可达）＋ `DiagnosticSpanTest`（`Option` 的 note 无源码声明处时不画 label）。

**实现补充（落地时定下的细节）**

1. **`Option` 在 prelude 的根作用域**：用户再写 `enum Option<T>` 直接报重复定义，不会被静默遮蔽。
   内置变体符号的位置是零长度 span，所以涉及声明处的 note 只有文字、没有 label（`diag.explicit-type-arg-count.note`）。
2. **`null` 模式是独立 AST 节点**（`Pattern.Null`），不是伪造的 `Pattern.Variant`：
   它与 `Option.Null` 归一化成同一个构造器，因此两者能互相判重（后者报不可达），
   而裸标识符 `Null` 仍是绑定（会触发 `diag.binding-named-like-variant`）。
3. **嵌套 `Option` 只查写出来的类型**：`Option<Option<Num>>`、`?Option<Num>`、`Option<?Num>` 都在
   `namedTypeApp` 里报错；通过类型变量间接嵌套（`Option<T>` 的 `T` 后来解成 `Option<Int>`）暂不查，
   等 L3 的降级阶段统一拒绝。
4. **未绑定类型变量的显示**：面向用户的诊断用 `Type.prettyUser()`，把 `Var(3)` 渲染成 `α`
   （例如 `set n : Num = null` → 「实际 `Option<α>`」）；符号表转储仍用 `pretty()` 保留下标。
5. **`?(Num, Str)`**：`Expr.Identifier.generics` 只装标识符，可空元组装不进去，报 `diag.option-arg-not-name`。
   元组类型进泛型实参是独立议题（与 `Array<(Num, Str)>` 同一个洞）。

### 11.4 宏模型（R3，v0.16 定案）

**定位**：宏不是代码生成的唯一手段。四种机制分工覆盖代码生成：

| 机制 | 负责 |
| --- | --- |
| 编译期常量（A） | 算值：编译期算术、常量表、常量字符串拼接（R2） |
| 泛型单态化 | 同一份源码按不同类型生成不同函数 |
| 函数内联 | 把已有函数体搬到调用点（Q7 阈值） |
| 语法宏（D） | 前三者表达不了的语法级生成：语句模板、新声明、变参形状 |

能用前三种解决的，不用宏。

**分两阶段（Q1）**：

1. **A：值级 comptime 求值先做。** 编译期执行普通函数，参数须为编译期常量，返回常量值；
   不接触语法、不生成标识符，因此天然没有卫生问题；跨文件与普通函数一样经 `use` 导入。
   覆盖常量求值、常量表、常量字符串拼接（R2），产物落在 HIR 的 `comptimeValues`。
2. **D：语法宏后置，采用卫生语义。** 宏接收 AST 片段并返回 AST；宏定义处引入的标识符自动改名，
   调用点传入的标识符保持调用方作用域（混合卫生）。由此确定 R3 的两个问题：
   - **能生成新标识符**：可以，但那是宏私有的名字；用户可见名/导出名不受影响，
     命名冲突仍按 Q8 报错，不违反 P4（ABI 只约束导出名）。
   - **能跨文件**：宏定义随模块经 `use` 导出；展开结果的 AST 记录**定义处与调用处两份 span**，
     分别用于定义侧诊断与调用侧 source map。
   - 不采用 B（文本宏：无类型、无 span）与 C（非卫生 AST 宏：变量捕获）。
     从 C 改 D 会破坏既有宏语义，所以语法宏一开始就按 D 定语义。

宏仍在 L0、进入 L1 前展开完毕（6.0）；语法宏展开结果不产生新的 IR 层。

---

## 12. 术语表

| 术语 | 含义 |
| --- | --- |
| **profile** | 目标处理器等级（`MICRO`/`LOGIC`/`HYPER`/`WORLD`），决定 `@ipt` 与可用指令 |
| **ipt** | instructions per tick，每 tick 可执行的指令数 |
| **SCC** | 强连通分量（调用图上的），用于识别递归 |
| **帧（frame）** | 递归函数在内存块中的一块连续槽位 |
| **静态记录** | 不逃逸闭包在编译期为每个创建点固定分配的一块记录，零运行时分配 |
| **跳转表** | 存放函数入口地址的内存数组，用于间接调用；地址是 L6 的重定位项 |
| **重定位（relocation）** | 把数据段里的符号解析成最终行号；只用于跳转表，控制流本身不重定位 |
| **踩空** | 跳转目标指向 `length`（末尾裸标签），`@counter` 越界被重置 |
| **预算账本** | 贯穿各层的指令条数计数器 |
| **下降（lowering）** | 从高抽象层变换到低抽象层 |
| **合法化（legalization）** | 把下层不支持的构造改写成下层支持的构造 |
| **逃逸（escape）** | 值超出了它的创建作用域（存进变量、进数组、跨 tick、跨处理器） |

---

## 附录 A：指令效果分类表

> 用于 L2 的 `Effects` 初值。`P` = Pure，`R` = Read，`W` = Write，`B` = Buffer append，`F` = Flush，`C` = Control，`H` = Hidden state。

| 指令 | 分类 | 备注 |
| --- | --- | --- |
| `op` / `select` / `lookup` / `packcolor` / `unpackcolor` / `noop` | P | `noop` 仍占 1 条 |
| `set` | P | 目标为 `@counter` 时改判 `C`；目标为导出变量时加 `W(VARIABLE)` |
| `jump` / `end` / `stop` | C | |
| `wait` | C + H(WAIT_TIMER) | 不可 DCE |
| `read` / `write`（cell/bank） | R/W(MEMORY) | 越界：读 `null`、写忽略 |
| `read` / `write`（`@this` 变量名） | R/W(VARIABLE) | 字符串键，跨处理器 |
| `sensor` | R(ENTITY) | `@time`/`@tick`/`@counter` 为 volatile；读不到时返回 NaN，写回变量后变 null |
| `radar` / `uradar` / `ulocate` | R(ENTITY) + H(RADAR_CACHE) | 30 tick 缓存，指令实例级 |
| `ubind` | W(UNIT) + H(BIND_COUNTER) | **绝不 CSE** |
| `ucontrol` * | W(ENTITY) | 同时刷新控制计时器 |
| `getlink` | R(LINKS) | |
| `control` / `setprop` / `status` | W(ENTITY) | |
| `draw` * | B(GRAPHICS_BUFFER) | 顺序敏感 |
| `drawflush` | F(GRAPHICS_BUFFER) + W(ENTITY) | |
| `print` / `printchar` / `format` / `localeprint` | B(TEXT_BUFFER) | 同缓冲区可合并；缓冲区不可读 |
| `printflush` | F(TEXT_BUFFER) + W(ENTITY) | |
| `message` | F(TEXT_BUFFER) + W(GLOBAL) | 仅 WORLD |
| `setflag` / `getflag` | W/R(GLOBAL_TAG) | 仅 WORLD |
| `spawn` / `bullet` / `effect` / `explosion` / `setblock` / `setrule` / `cutscene` / `playsound` / `playmusic` / `setmarker` / `makemarker` / `weatherset` / `spawnwave` | W(WORLD) | 仅 WORLD |
| `getblock` / `weathersense` | R(WORLD) | 仅 WORLD |
| `fetch` / `query` | R(WORLD) | 仅 WORLD |
| `setrate` | W(COUNTER) + W(WORLD) | 仅 WORLD，改 `@ipt` |
| `sync` / `clientdata` | W(NETWORK) | 仅 WORLD |

---

## 附录 B：存储层级速查

```
┌─────────────────────────────────────────────────────────────┐
│ 变量槽（无限）                                              │
│   number(double) / object / string / null                   │
│   名字 = 标识符；跨处理器需 read/write @this "名字"         │
├─────────────────────────────────────────────────────────────┤
│ Memory Cell  64 槽   ┐                                      │
│ Memory Bank 512 槽   ├─ 建筑级，可被多个处理器链接=共享内存 │
│   可存任意值（D9）；数字索引访问；越界读 null / 写忽略      │
├─────────────────────────────────────────────────────────────┤
│ 全局 flag（仅 WORLD）  number                               │
│ 单位 flag              1 number / 单位                      │
├─────────────────────────────────────────────────────────────┤
│ 处理器私有：@counter / @unit / graphicsBuffer(256) /        │
│             textBuffer(400) / radar缓存(30 tick) / wait 计时│
└─────────────────────────────────────────────────────────────┘
```

> 上图未画 `world-cell`（512 槽，特权），以及 `world-message` / `world-switch`——它们与普通版本同构，只是 `privileged = true`。

---

## 附录 C：决策记录

| ID | 决策 | 状态 | 依据 |
| --- | --- | --- | --- |
| D1 | 递归用 C 方案（SCC 按需栈帧），非递归函数用无栈调用点特化 | ✅ 已定 | 栈式递归使函数体 ×3~5，1000 条上限不可接受 |
| D2 | 闭包 B 默认（记录 + 跳转表），A 作为逃逸分析优化 | ✅ 已定 | 表达力与成本平衡；跨处理器闭包 v1 禁止 |
| D3 | `extern X[: Type]` 作外部链接声明 | ✅ 已定 | 不复用 `use`，避免与模块导入混淆 |
| D4 | 超 1000 时自动分拆到多处理器 + `read/write` 通信 | ✅ 已定 | 用户明确选择 |
| D5 | 4 档 target profile，编译期能力检查 | ✅ 已定 | `ipt` 差 500 倍，被动适配不可行 |
| D6 | 语言暴露 `Array`/`Map`，映射 cell/bank + 多 bank 拼接 | ✅ 已定 | 用户明确选择 |
| D7 | 字符串是一等值 | ✅ 已定 | 用户明确选择 |
| D8 | DESUGAR 重做为 AST → HIR | ✅ 已定 | 分层干净；AST 只作语法层 |
| D9 | cell/bank 可存任意值（含对象） | ✅ 已定（已对源码确认） | `objectMemory` + `numberMemory` + `sentinel` 做 tagged union |
| D10 | IR 带 effect 字段；优化只做**保序** | ✅ 已定 | 字段后补代价极高；依赖图重排不排期 |
| D11 | 宏：先做值级 comptime（A），语法宏后置并采用 D 的卫生语义 | ✅ 已定（R3，v0.16） | 先覆盖值级需求；卫生语义避免变量捕获，且从 C 改 D 是破坏性变更 |
| D12 | 开发者声明递归深度 → 编译器折算所需外部内存 | ✅ 已定 | 用户明确选择 |
| D13 | 语言层区分 `Int` 与 `Num`，底层同为 double | ✅ 已定 | 语义清晰、零运行时代价；降级细则见 D18 |
| D14 | 逻辑在各客户端独立执行，编译器不建模同步 | ✅ 已定 | 游戏语义如此；同步是逻辑作者的责任 |
| D15 | 雷达缓存 30 tick，且缓存挂在**指令实例**上 | ✅ 已定（源码确认） | `timer.get(30f)`；影响 effect 粒度与 CSE |
| D16 | 跳转目标用**标签**，由游戏解析；编译器不产出数字跳转目标 | ✅ 已定 | `LParser` 原生支持标签，省掉全局重定位 |
| D17 | 返回地址用 `@counter` 自定位（`op add __ra @counter 1`），不用行号 | ✅ 已定 | `set` 不吃标签；自定位同时让产物抗手工编辑 |
| D18 | `Int / Int` → `div` 返回 `Num`；溢出/除零运行时为 `null`；`Num → Int` 用 `floor` | ✅ 已定 | 用户明确；`Int` 装不下 null，故返回 `Num` |
| D19 | 字符串仅支持编译期常量拼接 | ✅ 已定 | `@textBuffer` 不可读，运行期无法取回 |
| D20 | 编译期元信息用属性 `$[...]` / `$![...]` | ✅ 已定 | Rust 风格；`$` 是唯一未占用的 sigil |
| D21 | 除法按除数"能否证明非零"分型：`Num` / `?Num` | ✅ 已定 | 零指令开销，把除零风险前移到编译期 |
| D22 | `@` 只暴露 `GlobalVars` 白名单 | ✅ 已定 | 避免泄漏游戏内部命名空间 |
| D23 | `LAccess` 不暴露，封装成对象字段（API） | ✅ 已定 | 类型化、可发现、与游戏命名解耦 |
| D24 | `@ctrl*` 与 `@color*` 不暴露；`@status-*`、`@*Count` 暴露 | ✅ 已定 | 控制器走 `Controller` 枚举；颜色已有 `0%` 字面量 |
| D25 | 字段访问**完全取代** `sensor`，不留逃生口 | ✅ 已定 | 保留后门 = 字段表永远停在"常用集" |
| D26 | 不做通用联合；可空用泛型枚举 `Option<T>`（`Null`/`Some`），null 作 niche 零 tag | ✅ 已定 | 运行时无 typeof，两个对象变体不可判别；`Option<T>` 让类型系统零改动 |
| D27 | `??` 作为 `Option` 的消解语法糖，降为单条 `select` | ✅ 已定 | 目标机唯一的无分支二选一指令 |
| D28 | 删除 `Null` 类型；`null` 的类型为 `Option<α>`；变体**保留 `Null`** | ✅ 已定 | 与值 `null` 同词，用户只需记一个词；顺带消灭 `null == 0` |
| D29 | `extern` 链接用**入口处一次性非空断言**，而不是返回 `Option` | ✅ 已定 | 每项 2 条 vs 每个使用点解包；把"没连上"变成入口的明确错误 |
| D30 | 对象数组读 `Option<T>`、数值数组直接读 `T` | ✅ 已定 | 数值未写槽是合法的 0，对象未写槽是 null |
| D31 | `??` 只在 RHS「无需计算」时降到 `select`；否则走分支保短路 | ✅ 已定 | `select` 无条件求值两侧；判据用语法 + 常量折叠即可 |
| D32 | 嵌套 `Option<Option<T>>` 直接报错 | ✅ 已定 | null-niche 会塌陷；给逃生口等于让用户自己维护 tag |
| D33 | `?` 是任意位置的类型前缀（`Array<?Num>` 合法） | ✅ 已定 | `?` 只是 `Option<T>` 的糖，没有理由在嵌套位置失效 |
| D34 | 联合类型 `A \| B` 一律报错（语法错误，parser 报） | ✅ 已定 | 语言暂不支持；早报比留到类型检查更好 |
| D35 | `?T` 与 `T` 的 null-niche 降级在 L3 落地，类型系统不新增节点 | ✅ 已定 | `Option<T>` 复用泛型枚举机制 |
| D36 | 分区层**不区分客户端**：产物对所有客户端相同，不按客户端拆分区/插通信 | ✅ 已定 | 逻辑本就各客户端独立执行，产物静态且唯一；`@client*` 走 volatile 即可 |
| D37 | 宏定位为与编译期常量、函数内联、泛型单态化共同覆盖代码生成 | ✅ 已定（v0.16） | 能用前三者解决的不用宏；语法宏只做语法级模板与新声明 |

---

## 附录 D：源码核实记录（v0.2 起）

> 全部对照 `reference/Mindustry`。**标注"修正"的条目改掉了更早版本的原文。**

| 事实 | 结论 | 位置 |
| --- | --- | --- |
| 四档 `ipt` | 2 / 8 / 25 / 8 | `content/Blocks.java:6898,6905,6916,7003` |
| `WORLD` 的 `maxInstructionsPerTick` | **1000**（所以 `setrate` 上限确是 1000） | `Blocks.java:7007` |
| 非特权 `setrate` | 被 clamp 到 `instructionsPerTick`，**不能提速** | `logic/LExecutor.java:1224` |
| `maxInstructions` | 1000 | `LExecutor.java:40` |
| `maxInstructionScale` | 5，且 `accumulator` 被截断 | `LogicBlock.java:45,557` |
| 链接范围默认值 | `8 * 10`（logic/hyper 覆盖为 `8*22`/`8*42`，world 为 `MAX`) | `LogicBlock.java:49` |
| `memoryCapacity` 默认 | **32**；实例覆盖 cell 64 / bank 512 / world-cell 512 | `MemoryBlock.java:17`、`Blocks.java:6924,6930,7016` |
| 内存槽位模型 | `objectMemory` + `numberMemory` + `sentinel` = **tagged union**，初值 0 | `MemoryBlock.java:54-66` |
| 越界读 | 返回 **`null`（对象）**（修正：原写 NaN） | `MemoryBlock.java:90-104` |
| 越界写 | 静默忽略 | `MemoryBlock.java:112-114` |
| 写只读常量 | `set` 与 `select` 都静默跳过 | `LExecutor.java:845,898` |
| 雷达缓存 | **30 tick**（修正：原写 40），缓存在 `RadarI` 实例字段上 | `LExecutor.java` RadarI |
| `graphicsBuffer` / `displayBuffer` / `textBuffer` | 256 / 1024 / 400 | `LExecutor.java:43-45` |
| 消息建筑文本 | `maxTextLength = 400`、`maxNewlines = 24` | `MessageBlock.java:29-30` |
| `draw` 参数打包 | `packSign` = 低 9 位 + 符号位 → **-511..511** | `LExecutor.java:1027` |
| 每行 token 上限 | **16**，超出报 "Line too long" | `LParser.java:10,127` |
| 分词分界符 | `\n`、空格、`\t`、`#`、`;`、`"`，其余字符都可进 token | `LParser.java:100` |
| 单位死亡后的读取 | 字段冻结，`@dead=1`、`@controlled=0`、`@controller=null`；`sensor` 未知属性返回 `NaN` | `UnitComp.java:280,299,312` |
| `LVar` 表示 | `isobj` 区分；字符串就是 `objval` 里的 `String` | `LVar.java:12-14` |
| `@link` 与用户变量同名 | **链接优先** | 用户确认 + `LAssembler.putVar/putConst` |
| `@counter` 时序 | `instructions[counter.numval++].run()` → **先自增再执行**，执行期 `@counter` 已指向下一条 | `LExecutor.java:118` |
| `@counter` 可当操作数 | 由 `putVar` 注册为普通变量（与 `executor.counter` 同一 LVar），不是常量 | `LAssembler.java:22`、`LExecutor.java:135` |
| 标签解析 | 单 token 且以 `:` 结尾；重名报错；上限 **`maxJumps = 500`** | `LParser.java:11,157-165` |
| `jump` 目标 | 能 `parseInt` → 行号；否则 → 标签名，交给后期解析 | `LParser.java:170-173` |
| 非特权处理器上的特权指令 | **静默替换为 `InvalidStatement`**，不报错 | `LParser.java:190-192` |
| 非有限数的归宿 | `setnum` 遇 `isNaN \|\| isInfinite` → 写回 **`null`（对象）**；因此除零/溢出/`sqrt(-1)` 全都变 null | `LVar.java` `setnum` / `invalid` |
| `null` 与 `0` | `num()` 把 null 读成 0 → **`null == 0` 为真**；只有 `===` 能区分 | `LVar.java` `num` / `setnum` |
| `@` 是单一命名空间 | `GlobalVars.init()` 把全局量、content、**LAccess 传感器**、对齐、颜色、音效全部注册成 `@xxx` | `logic/GlobalVars.java:41-155` |
| 数学常量 | `@pi @e @degToRad @radToDeg`；另有 `π` 作为 `@pi` 的别名 | `GlobalVars.java:59-63` |
| 时间/地图/网络 | `@time @tick @second @minute @waveNumber @waveTime @mapw @maph @server @client` | `GlobalVars.java:68-82` |
| 客户端（故意不同步） | `@clientLocale @clientUnit @clientName @clientTeam @clientMobile @clientMusicPlaying @clientCurrentMusic` | `GlobalVars.java:85-91` |
| 音效与颜色 | `@sfx-<name>`、`@color<Name>` | `GlobalVars.java:99-106,143-148` |
| content 注册 | item / liquid / block / unit / team / weather / `@status-<name>` | `GlobalVars.java:110-141` |

### v0.2 修正（对 v0.1）

1. 雷达缓存 **40 tick → 30 tick**，粒度由"每处理器"改为"每条指令实例"。
2. 内存越界读 **NaN → `null`**。
3. 存储层级补齐 **`world-cell`**（并注明 `world-message`/`world-switch`）。
4. 容量**不再硬编码**：默认 32、实例覆盖、运行时可 `sensor @memoryCapacity`。
5. 外部链接声明 `use X: Type` → **`extern X[: Type]`**（Q9）。
6. 新增 **`Int` / `Num` 语言层区分**（D13）。
7. 1.6 由"多处理器与帧差"改写为**"执行与同步模型"**（D14，客户端独立执行）。
8. 1.4 补充 token 上限、分词字符集、`setrate` 的真实约束。

### v0.3 修正（对 v0.2）

1. **L6 不再做"标签 → 行号"**（D16）：`jump` 直接写标签，由游戏在导入时解析。L6 只剩标签分配/校验、预算、数据段地址。
2. **8.1 调用协议改为 `@counter` 自定位**（D17）：原文 `set __ra_k <ret_k>` 是**错的**——`set` 吃不到标签。正确写法是 `op add __ra_k @counter 1`。
3. **8.2 间接调用给出 A/B/C 三方案**，默认 A（发射期算地址），并说明各自的编辑鲁棒性与成本。
4. 1.1 / 1.4 补充：`@counter` 先自增再执行；标签必须独占一行、不能是纯数字、上限 500；**非特权处理器上的特权指令被静默丢弃**。
5. 术语表「重定位」缩小为"只用于数据段"。

### v0.4 修正（对 v0.3）

1. **`div` 不是唯一来源**：`LVar.setnum` 把任何 NaN/Inf 都写成 null，所以溢出、`sqrt(-1)`、`log(-1)` 同样变 null（附录 D 补两条）。
2. 由 `num()` 把 null 读成 0 推出 **`null == 0` 为真**，判空必须用 `===`。
3. **修正 6.1 的折叠规则**：`x - x → 0`、`x * 0 → 0` 其实合法；真正非法的是恒等式（`x + 0 → x` 等）与 `x / x → 1`。
4. 新增 **8.0 三套语法域**，明确 `:` / `@` / `pragma` / `#` 分属不同域。
5. 新增 **8.7 编译期指令（`pragma`）**，替换原先的 `@depth` 写法（D20）。
6. `Expr.Annotation`（v0.5 已改名 `Expr.TypeAnnotation`）明确为**类型/联合/可空标注**（`x: ?T`、`x: A | B`），不是装饰器。
7. 字符串限制为**编译期常量拼接**（D19）。

### v0.5 修正（对 v0.4）

1. `Expr.Annotation` → **`Expr.TypeAnnotation`**（代码已改名，文档同步）。
2. **除法分型**（D21）：除数可证非零走 `Num`，否则 `?Num`；两条路径生成同一条 `op div`，只差静态类型。**同一规则扩展到 `//`（`?Int`）、`%`、`%%`**——它们除零时同样产 null。新增 `NonZero` 分析、`?Num` 的三种消解方式、以及"除数非零 ≠ 结果有限"的残余风险（R8）。
3. **`pragma` 改为属性**（D20）：`$![...]` 文件级、`$[...]` 元素级，Rust 风格；属性挂在 `Stmt` 上，不引入新语句。
4. **新增 8.8 `@` 白名单**（D22/D23）：只暴露 `GlobalVars` 白名单；`LAccess` 不暴露，改由对象字段（API）表达。
5. 8.0 语法域表加入 `$`，并写明四条"互不替代"的硬规则。

### v0.6 修正（对 v0.5）

1. `@` 白名单收紧：**移除 `@ctrl*` 与 `@color*`**；`@status-*`、`@*Count` 保留（D24）。控制器改由 `Unit.controller` 返回 `Controller` 枚举。
2. **R9 定为"字段完全取代 `sensor`"**（D25），并补上"字段表必须完整"的代价说明。
3. 明确 object 字段大量是 `?Unit` / `?Building` / `?Content` —— 这也是 `?T` 必须是泛型 `Nullable<T>` 的理由。
4. R7 / R8 / R11 移入已定；11.2 只剩 R3（宏）、R5（分区客户端差异）、R10（`?Int`）。

### v0.7 修正（对 v0.6）

1. **R10 定案**：`//` 返回 `?Int`（除数可证非零时 `Int`）；**索引与地址不强制 `Int`**——目标机本来就 `numi()` 截断，强制只会多出 `op floor`。
2. **联合类型重新评估**（D26）：运行时 tag 只有 `isobj` 一位（数字 vs 对象），且语言没有 typeof 指令 → 两个对象变体**不可判别**。因此不做通用联合：`?T` 走专用 `Nullable<T>`，多分支用 `enum`。
3. 补充 `isNumber(x) ≡ strictEqual(x, x + 0)` 的 2 指令 idiom，作为将来"受限联合 `Num | T`"的实现依据。
4. 记录现状：`?Num` 当前会报 `diag.union-not-supported`，落地前需先把 `Null | T` 形状归一化为 `Nullable<T>`。
5. 新增 R12（`Nullable<T>` 的落地面）、R13（两变体枚举 → `?T` 的识别规则）。

### v0.8 修正（对 v0.7）

1. **可空类型改为泛型枚举 `Option<T> { Null, Some(T) }`**（D26 改写）。`?T` 与 `Null | T` 都是 `Option<T>` 的糖。
2. 由此**类型系统零改动**：不再需要新增 `Nullable` 节点，也不需要 `T ≤ ?T` 之类的规则；`Option<Num>` 不能当 `Num` 用由普通统一失败保证。
3. 新增 **null-niche 通用规则**：任何"一个无载荷变体 + 其余都有载荷"的枚举都能用 null 当 tag，`Some(x)` 零指令、零额外变量。
4. 新增 **8.9 `??` 运算符**（D27，提案）：`Option<T> ?? T → T`，降为单条 `select`；记录短路/急求值两种代码生成与四条限制。
5. R12 缩小为"脱糖 + niche 降级"，新增 R13（`??` 短路判定）、R14（嵌套 Option 塌陷）。

### v0.9 修正（对 v0.8）

1. **四个 `Null` 收敛成一个**（D28）：
   - 删除 `Null` **类型**（`BuiltinType.Null`、prelude 注册、`x: Null`）；
   - `null` 字面量的类型改为 `Option<α>`；
   - 变体定名 **`None`**（`Option.None`），不再叫 `Option.Null`（**v0.10 已改回 `Null`**）；
   - parser 的 `?T` 直接脱糖为 `Option<T>`，不再合成名为 `Null` 的标识符。
2. 顺带关洞：`x === null` 现在要求 `x: Option<T>`，于是 `Num === null`、`0 == null` 都是类型错误。
3. 新增 R15（非 Option 类型的非空不变式，需要 definite assignment）、R16（`Option` 需注册为 builtin，因为 `null` 的类型依赖它）。

### v0.10 修正（对 v0.9）

1. **变体名改回 `Null`**（D28 修订）：与值 `null` 同词，用户不必记"变体叫 `None`、值叫 `null`"两套词汇。**`Null` 类型仍然是删除的**——只有"类型 `Null`"这一个角色被去掉。
2. 补充 B 方案的硬约束：`null` 与 `Option.Null` 是**同一个构造子**，`null` 在 HIR 脱糖为 `Option.Null`；`match` 的 `null` 模式要计入穷尽性覆盖；`x: Null` 的报错必须指向 `Option<T>`。

### v0.11 修正（对 v0.10）

1. 新增 **8.10 非空不变式（R15）**：
   - **L1 对象类型**：把所有 null 源（sensor 字段、`read`、`getLink`、`@unit`/`@clientUnit`、未初始化变量、落空返回、`extern`、对象数组槽）挡进 `Option<T>`；
   - **L2 数值类型**：溢出仍会产 null，无法消除，但 `num()` 的归一化让它在算术里等价于 0；
   - 三个执行机制：字面量类型、definite assignment、definite return。
2. **D29**：`extern` 用入口处非空断言（2 条/项），而不是把每个使用点变成 `Option`。
3. **D30**：对象数组与数值数组的读类型不对称（`Option<T>` vs `T`）；并记录内存块对象槽初始是数字 0、必须分配时写满 null。
4. 记录 `$![debug]` 下 `Some(x)` 的空自检（2 条指令）。

### v0.12 修正（对 v0.11）

1. **R13 定案**（D31）：`??` 只在 RHS「无需计算」时降到 `select`——字面量、单个变量、已折叠的常量；其余（字段读、下标读、调用、未折叠算术、volatile 全局量）走分支保短路。补了一张判定表与三条理由。
2. **R14 定案**（D32）：`Option<Option<T>>` 直接报错，不提供"强制加 tag"的逃生口。
3. R15 / R16 从"待定"移入"已定"；11.2 现在只剩 R3（宏）、R5（分区客户端差异）、R12（`Option` 落地面）。

### v0.13 修正（对 v0.12）

1. **可空语法统一为前缀 `?T`**。文档此前写成 `T?` 是错的——现有 parser 的 `anonymousEnum()` 一进来就 `check(QUESTION_MARK)`，本来就是前缀。
2. 记录 parser 的现状：`?` 只允许出现在**标注开头**，所以 `Array<?Num>` 目前解析不了。要么补类型参数位置的 `?`，要么规定只能写 `Array<Option<Num>>`（并入 R12 待定）。
3. R12 标记为已认可（含上述子项）。

### v0.14 修正（对 v0.13）

1. **D33**：`?` 下沉为**任意位置**的类型前缀，`Array<?Num>`、`?Array<?Num>` 都合法；类型表达式文法写成 `typeExpr := '?' typeAtom | typeAtom`。
2. **D34**：联合类型 `A | B` / `?A | B` 一律**报错**，且在 **parser** 就报（不再留到 `annotationToType`）；`Expr.TypeAnnotation.types` 在合法代码里恒为 1 个元素，保留 `Seq` 只为报错恢复。
3. **D35**：null-niche 降级明确落在 L3，类型系统不新增节点。
4. R12 从"待定"转为 **11.3 实现任务**，拆成六步（Parser → BuiltinType → Resolver → TypeInferencer → Exhaustiveness → L3），并给了三条正例 / 三条反例的验收标准。
5. 11.2 现在只剩 **R3（宏）** 与 **R5（分区客户端差异）** 两条真待定项。

### v0.15 修正（对 v0.14）

1. **R5 定案（D36）**：分区层**不建模客户端差异**——产物只有一份、静态且所有客户端相同，不为"某客户端看到另一状态"拆分区或生成协议；`@client*` 按 volatile 处理（1.6 / 6.5 / 8.4 / 11.1）。
2. 11.2 只剩 R3（宏）；2.3 的"仍待细化"同步收敛。
3. **11.3 的 R12 前五步已落地**（Parser / BuiltinType / Resolver / TypeInferencer / Exhaustiveness），
   第六步的 L3 null-niche 降级随 L3 一起做；落地时定下的细节见 11.3 末尾的「实现补充」。
4. 明确 `?` 必须带类型原子：`?` 后面不是类型名时报错（不再接受 `-> ?` 这种"可空任意"写法）；
   联合类型 `A | B` 在 **parser** 报错（D34），`Expr.TypeAnnotation.types` 在合法代码里恒为 1 项。

### v0.16 修正（对 v0.15）

1. **R3 定案**：宏分两阶段——先做值级 comptime（A，算常量/常量表/R2 常量拼接），
   语法宏后置并采用 D 的卫生语义；宏定义可跨文件经 `use` 导出，展开 AST 记定义/调用双 span。
2. 宏定位为与编译期常量、函数内联、泛型单态化共同覆盖代码生成（D37）；能用前三者解决的不用宏。
3. 11.2 已清空；Q1 / 6.0 / M7 / D11 同步更新，新增 11.4 记录宏模型细节。

### v0.17 修正（对 v0.16）

1. **M0 落地**：新增 HIR 数据结构与 `DESUGAR` pass，类型推断迁移到 `HirProgram`；
   Pipeline 变为 `PARSING → RESOLUTION → DESUGAR → TYPE_INFERENCE`。
2. `use` 被丢弃，`for`/`while` 归一化为 `HirStmt.Loop`，`break`/`continue` 的目标变成字符串标号。
3. 新增 `-dump=hir`（Gradle `:mlogix:compile-hir`）与 `test/hir/HirTest.kt`；现有测试全绿。
4. 记录 M0 过渡状态：HIR 暂时沿用现有 `Type`（泛型单态化前仍可能含 `Type.Var`），
   类型表达式节点保留，`extern`/comptime 缺席，`EXHAUSTIVENESS` 仍嵌在 `TYPE_INFERENCE` 内。

### v0.18 修正（对 v0.17）

1. **删除 `Symbol.values`**：符号表记录只保留 id/name/type/span/typeScheme。声明形状查询统一走
   `HirDeclIndex`（枚举变体、结构体字段/方法、类型参数、方法所属结构体、类型参数个数）。
2. `StructField.semanticType/typeOrigin` 与 `EnumVariant.payload` 成为 HIR 上的语义字段；
   结构体字段类型/来源不再回写符号。
3. `Option<T>` 在 DESUGAR 中由 `ResolutionResult.builtinOption` 的 DefId 合成为 `HirProgram.prelude`，
   类型推断不再为内置枚举写特殊分支。RESOLUTION 的成员表只作为解析期临时数据
   （`passes/resolution/ResolutionDecls.kt`）。
4. 去掉推断期的 `"inferred"` / `"final"` 临时槽：`inferred` 变为 TypeInferencer 本地强类型
   `pendingSymbolTypes` map，`final` 不再存储；求解终态统一回写 `Symbol.type` 与 HIR 表达式类型。
