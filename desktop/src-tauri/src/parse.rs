//! 内置解析规则:扫到的码里带着链接、机型号这类多余内容时,把电脑端真正要用的那一段挑出来。
//!
//! 规则写死在这里,不进配置 —— 改一条规则要改代码、重出包,所以界面只读地列出它们。
//! 用 `regex`(RE2)而不是手写匹配:RE2 保证线性时间,一条写坏的规则不会让扫码路径指数回溯。

use std::borrow::Cow;
use std::sync::LazyLock;

use regex::Regex;

pub struct Rule {
    /// 界面上显示的名字,说明这条规则针对哪种码
    pub name: &'static str,
    pub pattern: &'static str,
    /// 命中后替换成什么;`$1`、`${name}` 按 regex 的展开规则取捕获组。
    /// 替换的是**命中的那一段**,不是整条码 —— 所以"从码里取出某一段"的规则,
    /// pattern 必须两头都盖住(例如 `.*sn=([^&]+).*` 配 `$1`),否则只会就地挖掉一小块。
    pub replacement: &'static str,
}

/// 使用方给出的规则。每条都要配一个测试。
/// pattern 必须盖住整条码,否则只会就地挖掉一小块(见 Rule::replacement 的说明)。
/// 数组顺序 = 他定的:品牌 联想›华硕›惠普›机械革命,品牌内 C壳›D壳;联想 C壳内 来酷 排在 乐享服务 前。
/// 顺序决定界面列表的样子和先试谁。来酷那条钉 20 位、乐享那条取 8 位,来酷必须在前,
/// 否则 20 位先来酷的码会被乐享的 8 位闸截成前 8 位。
pub static RULES: &[Rule] = &[
    // 联想来酷C壳 乐享服务 二维码 解析:来酷标签的服务链接,s= 后面固定 20 位就是序列号(他确认长度固定)。
    // 钉死 20 位,好跟那条 8 位的乐享服务规则互不抢;域名闸只要求出现 lenovo 字母、不分大小写。
    // 必须排在那条 8 位的乐享服务规则之前 —— 否则 20 位会被它的 8 位闸截成前 8 位。
    Rule {
        name: "联想来酷C壳 乐享服务 二维码 解析",
        pattern: r"(?i)^.*lenovo.*s=([A-Za-z0-9]{20}).*$",
        replacement: "$1",
    },
    // 联想笔记本标签上的服务链接:官方说 S/N 主机编号以 PF/R3/R0/S1 等开头、共 8 位,
    // 所以取 s= 后面那 8 位;下划线后面的 10 位不是序列号,不取。
    // 域名判定只要求出现 lenovo 字母。大小写一律不收窄:标签上偶尔出现小写,
    // 这种兜底比漏命中好。解析层保留扫到的原样,是否转大写由界面开关决定。
    Rule {
        name: "联想C壳 乐享服务 二维码 解析",
        pattern: r"(?i)^.*lenovo.*s=([A-Za-z0-9]{8}).*$",
        replacement: "$1",
    },
    // 联想D壳 二维码 解析 1:标签把"小写/数字前缀 + 8 位大写序列号 + 数字尾段"连在一起扫出来。
    // 序列号的判据是"大写开头的 8 位"、且前面必须有一段**以小写字母开头**的小写/数字 ——
    // 只要求"小写或数字"会让单个数字也当得上前缀,把 AB1234567X 这类序列号截错。
    // 前缀字母不限 PF/MP;这里刻意不分大小写:小写前缀 + 大写序列号正是判据本身。
    Rule {
        name: "联想D壳 二维码 解析 1",
        pattern: r"^[a-z][a-z0-9]*([A-Z][A-Z0-9]{7})[0-9]*$",
        replacement: "$1",
    },
    // 联想D壳 二维码 解析 2:标签扫出来是 SN(8 位)+MO(12 位)连着的 20 位全大写串,只取 SN 送窗口。
    // 他列的拒绝全部落回原样,靠形状闸自己挡:含小写、长度≠20、第 1/2 位非字母、
    // 第 9 位(MO 首位)非字母、GS1 的 1S 开头(首位是数字)。刻意不分大小写:小写就是别的码,不救。
    // MO 前缀白名单他没传 = 不限制,没做。
    Rule {
        name: "联想D壳 二维码 解析 2",
        pattern: r"^([A-Z]{2}[A-Z0-9]{6})([A-Z][A-Z0-9]{11})$",
        replacement: "$1",
    },
    // 华硕支持链接:序列号是最后一段路径。域名闸只要求出现 asus 字母、不分大小写;
    // 结尾有没有一个点都收(扫到的码和手写文本都可能带)。
    Rule {
        name: "华硕C壳/D壳 二维码 解析",
        pattern: r"(?i)^.*asus.*/([A-Za-z0-9]+)\.?$",
        replacement: "$1",
    },
    // 惠普资产标签的 DataMatrix:第一段是序列号,第二段是机型 SKU(7 位 + # + 3 位),
    // 后面还有尾段。SKU 的形状是"这是惠普标签"的判据 —— 光"带逗号"会把别的码也截断。
    // 不分大小写;命中的输出是否转大写由界面开关决定(默认开)。
    Rule {
        name: "惠普D壳 DataMatrix 解析",
        pattern: r"(?i)^([^,]+),([A-Za-z0-9]{7}#[A-Za-z0-9]{3})(,.*)?$",
        replacement: "$1",
    },
    // 机械革命D壳 二维码 解析:同方二维码服务链接(default.aspx?qr=…)的 qr 参数就是序列号。
    // 域名闸只要求出现 tongfang 字母、不分大小写;参数值不限长度,qr= 后面是什么就取什么。
    Rule {
        name: "机械革命D壳 二维码 解析",
        pattern: r"(?i)^.*tongfang.*[?&]qr=([A-Za-z0-9]+).*$",
        replacement: "$1",
    },
];

pub struct Compiled {
    name: &'static str,
    replacement: &'static str,
    re: Regex,
}

/// 写错的规则跳过而不是 panic:release 是 panic=abort,一次 panic 会带走整个服务。
fn compile(rules: &[Rule]) -> Vec<Compiled> {
    rules
        .iter()
        .filter_map(|rule| match Regex::new(rule.pattern) {
            Ok(re) => Some(Compiled { name: rule.name, replacement: rule.replacement, re }),
            Err(err) => {
                eprintln!("scanlink: 解析规则「{}」编译失败,已跳过: {err}", rule.name);
                None
            }
        })
        .collect()
}

static COMPILED: LazyLock<Vec<Compiled>> = LazyLock::new(|| compile(RULES));

/// 按顺序试每条规则,第一条命中就停。命中却产出空串时退回原文 —— 空串打进窗口
/// 等于"扫了没反应",和 label.rs 里空序列号退回原码是同一条理由。
/// `enabled` 是每条规则自己的小开关;主开关在调用方那边把关,这里只认规则级的。
pub fn apply<'a>(text: &'a str, enabled: &dyn Fn(&str) -> bool) -> (Cow<'a, str>, Option<&'static str>) {
    apply_with(&COMPILED, text, enabled)
}

fn apply_with<'a>(
    compiled: &[Compiled],
    text: &'a str,
    enabled: &dyn Fn(&str) -> bool,
) -> (Cow<'a, str>, Option<&'static str>) {
    // 头尾空格不参与判定:扫到的码可能带空白,规则只认内容本身。
    // 只影响判定,未命中仍原样返回扫到的原文(含空格)。
    let trimmed = text.trim();
    for entry in compiled.iter().filter(|entry| enabled(entry.name)) {
        let replaced = entry.re.replace(trimmed, entry.replacement);
        // 没命中,和命中了但结果一样,对使用方是同一件事:内容没被改写。
        if replaced.as_ref() == trimmed {
            continue;
        }
        if replaced.is_empty() {
            return (Cow::Borrowed(text), None);
        }
        return (Cow::Owned(replaced.into_owned()), Some(entry.name));
    }
    (Cow::Borrowed(text), None)
}

/// 界面上列出来的规则。取编译结果而不是原表,列出来的就是真正在跑的那几条。
pub fn listed() -> Vec<(&'static str, &'static str, &'static str)> {
    COMPILED
        .iter()
        .map(|entry| (entry.name, entry.re.as_str(), entry.replacement))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn all_on(_: &str) -> bool {
        true
    }

    fn run(rules: &[Rule], text: &str) -> (String, Option<&'static str>) {
        let compiled = compile(rules);
        let (out, hit) = apply_with(&compiled, text, &all_on);
        (out.into_owned(), hit)
    }

    fn rule(name: &'static str, pattern: &'static str, replacement: &'static str) -> Rule {
        Rule { name, pattern, replacement }
    }

    /// 规则表是空的,所以引擎本身必须能被单独测到 —— 否则等规则进来时就没有回归网。
    #[test]
    fn first_matching_rule_wins_and_later_ones_are_not_tried() {
        let rules = [
            rule("取链接参数", r".*[?&]sn=([^&]+).*", "$1"),
            rule("整条删掉", ".*", ""),
        ];
        let (out, hit) = run(&rules, "https://wms.local/asset?sn=AB12&x=1");
        assert_eq!(out, "AB12");
        assert_eq!(hit, Some("取链接参数"));
    }

    /// 替换只动命中的那一段。漏写两头的 `.*` 就会挖掉一小块而不是取出整条 ——
    /// 这条把那个坑钉住,以后写规则时能看见正确形状。
    #[test]
    fn an_unanchored_pattern_replaces_only_the_matched_part() {
        let rules = [rule("取链接参数", r"[?&]sn=([^&]+)", "$1")];
        let (out, _) = run(&rules, "https://wms.local/asset?sn=AB12&x=1");
        assert_eq!(out, "https://wms.local/assetAB12&x=1");
    }

    #[test]
    fn a_rule_that_yields_nothing_falls_back_to_the_original() {
        let rules = [rule("清空", r"SN\d+", "")];
        let (out, hit) = run(&rules, "SN12345");
        assert_eq!(out, "SN12345", "an empty result must not be typed");
        assert_eq!(hit, None);
    }

    #[test]
    fn no_match_leaves_the_text_alone() {
        let rules = [rule("取参数", r"[?&]sn=([^&]+)", "$1")];
        let (out, hit) = run(&rules, "30379");
        assert_eq!(out, "30379");
        assert_eq!(hit, None);

        let (out, hit) = run(&[], "anything");
        assert_eq!(out, "anything");
        assert_eq!(hit, None, "an empty rule table must never claim a hit");
    }

    #[test]
    fn a_rule_that_matches_but_changes_nothing_is_not_reported() {
        let rules = [rule("原样", "SN", "SN")];
        let (out, hit) = run(&rules, "SN12345");
        assert_eq!(out, "SN12345");
        assert_eq!(hit, None);
    }

    #[test]
    fn a_bad_pattern_is_skipped_not_fatal() {
        let rules = [rule("坏的", r"(unclosed", ""), rule("好的", "^A$", "B")];
        let compiled = compile(&rules);
        assert_eq!(compiled.len(), 1, "only the compilable rule survives");
        let (out, hit) = apply_with(&compiled, "A", &all_on);
        assert_eq!(out, "B");
        assert_eq!(hit, Some("好的"));
    }

    /// 使用方给的第一条规则:只有第二段像 HP SKU 才命中,只取第一段序列号。
    #[test]
    fn the_hp_rule_takes_the_first_field_only() {
        let (out, hit) = run(RULES, "AB1234567X,CD12345#AB2,16-zz0000YY");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, Some("惠普D壳 DataMatrix 解析"));

        // SKU 在、没有尾段:照样只取序列号
        let (out, hit) = run(RULES, "AB1234567X,CD12345#AB2");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, Some("惠普D壳 DataMatrix 解析"));

        // 带逗号但不是惠普标签:不命中,原样打出
        let (out, hit) = run(RULES, "ABC,DEF");
        assert_eq!(out, "ABC,DEF");
        assert_eq!(hit, None);

        // 没有逗号:整条就是序列号,内容没变,不算命中
        let (out, hit) = run(RULES, "AB1234567X");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, None);

        // 以逗号开头:第一段为空,不命中,原样打出
        let (out, hit) = run(RULES, ",CD12345#AB2");
        assert_eq!(out, ",CD12345#AB2");
        assert_eq!(hit, None);
    }

    /// 使用方给的第二条规则:联想服务链接里取 s= 后面那 8 位主机编号。
    #[test]
    fn the_lenovo_rule_takes_the_eight_char_serial_after_s() {
        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=AB12CD34_K9J8H7G6F5");
        assert_eq!(out, "AB12CD34");
        assert_eq!(hit, Some("联想C壳 乐享服务 二维码 解析"));

        // 没有 s= 的普通 URL 不命中
        let (out, hit) = run(RULES, "https://example.com/page?a=1");
        assert_eq!(out, "https://example.com/page?a=1");
        assert_eq!(hit, None);

        // s= 后面不足 8 位不命中,原样打出
        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=AB12CD");
        assert_eq!(out, "http://wx.lenovo.cn/s=AB12CD");
        assert_eq!(hit, None);

        // 形状全对但域名里没有 lenovo:不命中 —— 域名判定就是这道闸
        let (out, hit) = run(RULES, "https://example.com/s=AB12CD34_K9J8H7G6F5");
        assert_eq!(out, "https://example.com/s=AB12CD34_K9J8H7G6F5");
        assert_eq!(hit, None);

        // 域名大小写不影响判定
        let (out, hit) = run(RULES, "HTTP://WX.LENOVO.CN/s=AB12CD34_K9J8H7G6F5");
        assert_eq!(out, "AB12CD34");
        assert_eq!(hit, Some("联想C壳 乐享服务 二维码 解析"));

        // 序列号里出现小写也收(兜底);输出保留扫到的原样,不转大写
        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=ab12cD34_K9J8H7G6F5");
        assert_eq!(out, "ab12cD34");
        assert_eq!(hit, Some("联想C壳 乐享服务 二维码 解析"));

        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=ab12cd34_k9j8h7g6f5");
        assert_eq!(out, "ab12cd34");
        assert_eq!(hit, Some("联想C壳 乐享服务 二维码 解析"));

        // 两条规则互不抢:惠普那条要逗号,联想这条要 s=
        let (out, hit) = run(RULES, "AB1234567X,CD12345#AB2,16-zz0000YY");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, Some("惠普D壳 DataMatrix 解析"));
    }

    /// 联想来酷C壳:s= 后面固定 20 位就是序列号,整段取出。
    /// 20 位闸让它跟 8 位的乐享服务规则互不抢:来酷码落给来酷,乐享码落给乐享。
    #[test]
    fn the_laikoo_rule_takes_the_whole_s_value() {
        // 来酷:20 位整段取出
        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=870041049BLDX5CR0433");
        assert_eq!(out, "870041049BLDX5CR0433");
        assert_eq!(hit, Some("联想来酷C壳 乐享服务 二维码 解析"));

        // 乐享那种 8 位 + 下划线尾巴:来酷的 20 位闸不接,落给乐享规则
        let (out, hit) = run(RULES, "http://wx.lenovo.cn/s=AB12CD34_K9J8H7G6F5");
        assert_eq!(out, "AB12CD34");
        assert_eq!(hit, Some("联想C壳 乐享服务 二维码 解析"));

        // 域名里没有 lenovo 不命中,原样打出
        let (out, hit) = run(RULES, "https://example.com/s=870041049BLDX5CR0433");
        assert_eq!(out, "https://example.com/s=870041049BLDX5CR0433");
        assert_eq!(hit, None);

        // 头尾空格也收(上一笔 trim 的行为,顺带钉住)
        let (out, hit) = run(RULES, " http://wx.lenovo.cn/s=870041049BLDX5CR0433 ");
        assert_eq!(out, "870041049BLDX5CR0433");
        assert_eq!(hit, Some("联想来酷C壳 乐享服务 二维码 解析"));
    }

    /// 使用方给的第三条规则:小写/数字前缀后面那 8 位大写开头的段是序列号。
    #[test]
    fn the_lenovo_serial_rule_takes_the_eight_chars_after_a_lowercase_prefix() {
        let (out, hit) = run(RULES, "ab12cd34EF12GH348001");
        assert_eq!(out, "EF12GH34");
        assert_eq!(hit, Some("联想D壳 二维码 解析 1"));

        // 前缀字母不限 PF/MP:形状一样就命中
        let (out, hit) = run(RULES, "ab12cd34QR78ST908001");
        assert_eq!(out, "QR78ST90");
        assert_eq!(hit, Some("联想D壳 二维码 解析 1"));

        // 没有前缀(开头就是大写)不命中 —— 这道闸挡住普通大写码
        let (out, hit) = run(RULES, "EF12GH348001");
        assert_eq!(out, "EF12GH348001");
        assert_eq!(hit, None);

        let (out, hit) = run(RULES, "ABCDEFGH12");
        assert_eq!(out, "ABCDEFGH12");
        assert_eq!(hit, None);

        // 前缀只有一个数字不算前缀:惠普那种序列号不能被截错
        let (out, hit) = run(RULES, "AB1234567X");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, None);

        // 序列号后面跟字母不命中,原样打出
        let (out, hit) = run(RULES, "ab12cd34EF12GH34ABCD");
        assert_eq!(out, "ab12cd34EF12GH34ABCD");
        assert_eq!(hit, None);
    }

    /// 使用方给的第四条规则:华硕支持链接取最后一段路径作序列号。
    #[test]
    fn the_asus_rule_takes_the_last_path_segment() {
        let (out, hit) = run(RULES, "https://qs.asus.com/A1B2C3D4E5F6G7H8.");
        assert_eq!(out, "A1B2C3D4E5F6G7H8");
        assert_eq!(hit, Some("华硕C壳/D壳 二维码 解析"));

        // 结尾有没有点都收
        let (out, hit) = run(RULES, "https://qs.asus.com/A1B2C3D4E5F6G7H8");
        assert_eq!(out, "A1B2C3D4E5F6G7H8");
        assert_eq!(hit, Some("华硕C壳/D壳 二维码 解析"));

        // 域名里没有 asus 不命中
        let (out, hit) = run(RULES, "https://example.com/A1B2C3D4E5F6G7H8");
        assert_eq!(out, "https://example.com/A1B2C3D4E5F6G7H8");
        assert_eq!(hit, None);

        // 路径空不命中,原样打出
        let (out, hit) = run(RULES, "https://qs.asus.com/");
        assert_eq!(out, "https://qs.asus.com/");
        assert_eq!(hit, None);
    }

    /// 使用方给的第五条规则:同方二维码服务链接里 qr= 后面那段就是序列号。
    #[test]
    fn the_mechrevo_rule_takes_the_qr_parameter() {
        let (out, hit) = run(RULES, "http://qr.i-tongfang.com:8080/default.aspx?qr=1122334ABCD5566778");
        assert_eq!(out, "1122334ABCD5566778");
        assert_eq!(hit, Some("机械革命D壳 二维码 解析"));

        // 域名里没有 tongfang 不命中,原样打出
        let (out, hit) = run(RULES, "http://example.com:8080/default.aspx?qr=1122334ABCD5566778");
        assert_eq!(out, "http://example.com:8080/default.aspx?qr=1122334ABCD5566778");
        assert_eq!(hit, None);

        // 参数名不是 qr 不命中,原样打出
        let (out, hit) = run(RULES, "http://qr.i-tongfang.com:8080/default.aspx?sn=1122334ABCD5566778");
        assert_eq!(out, "http://qr.i-tongfang.com:8080/default.aspx?sn=1122334ABCD5566778");
        assert_eq!(hit, None);

        // 大小写不影响判定
        let (out, hit) = run(RULES, "HTTP://QR.I-TONGFANG.COM:8080/DEFAULT.ASPX?QR=1122334ABCD5566778");
        assert_eq!(out, "1122334ABCD5566778");
        assert_eq!(hit, Some("机械革命D壳 二维码 解析"));

        // qr= 后面没有内容不命中,原样打出
        let (out, hit) = run(RULES, "http://qr.i-tongfang.com:8080/default.aspx?qr=");
        assert_eq!(out, "http://qr.i-tongfang.com:8080/default.aspx?qr=");
        assert_eq!(hit, None);
    }

    /// 使用方给的第六条规则:SN(8)+MO(12) 的 20 位全大写串,只取 SN。
    #[test]
    fn the_lenovo_variant_rule_takes_the_sn_of_a_twenty_char_string() {
        for (code, sn) in [
            ("MP2QBFG2MPNXB4A2106T", "MP2QBFG2"),
            ("MP28JT19MPNXB26080FX", "MP28JT19"),
            ("MP1YLMQFMPNXB1222034", "MP1YLMQF"),
            ("MP2QBFG2R990B1927004", "MP2QBFG2"),
        ] {
            let (out, hit) = run(RULES, code);
            assert_eq!(out, sn);
            assert_eq!(hit, Some("联想D壳 二维码 解析 2"));
        }

        // 他列的拒绝全部落回原样:小写、第 2 位数字、第 9 位数字、GS1 开头、长度不对
        for code in [
            "mp2qbfg2mpnxb4a2106t",
            "MP2QBFG2mpnxb4a2106t",
            "R914DW6NR990B1927004",
            "12ABCDEF1234567890AB",
            "12345678901234567890",
            "MP2QBFG21PNXB4A2106T",
            "1S21CF000XCDMP28JT19",
            "21CF000XCD",
            "MPNXB1222034",
            "MP2QBFG2MPNXB4A2106TX",
        ] {
            let (out, hit) = run(RULES, code);
            assert_eq!(out, code, "must pass through untouched: {code}");
            assert_eq!(hit, None, "must not claim a hit for: {code}");
        }
    }

    /// 惠普也收小写:SKU 小写照样命中((?i) 放开了大小写)。
    #[test]
    fn the_hp_rule_accepts_lowercase_sku() {
        let (out, hit) = run(RULES, "AB1234567X,cd12345#ab2,16-zz0000YY");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, Some("惠普D壳 DataMatrix 解析"));
    }

    /// SKU 形状差一点就不命中:长度算,大小写不算。宁可原样打出,不要截错。
    #[test]
    fn near_miss_sku_shapes_do_not_hit() {
        for code in [
            "AB1234567X,ABC#AB2",          // SKU 前段太短
            "AB1234567X,CD12345#AB",       // 后段太短
            "AB1234567X,CD12345#AB23",     // 后段太长
            "AB1234567X,CD12345-AB2",      // 没有 #
            "X,Y,CD12345#AB2",             // SKU 不在第二段
        ] {
            let (out, hit) = run(RULES, code);
            assert_eq!(out, code, "must pass through untouched: {code}");
            assert_eq!(hit, None, "must not claim a hit for: {code}");
        }
    }

    /// 头尾空格不参与判定:两头锚定的规则(解析1/解析2)带空白照样命中;
    /// 华硕尾空格、惠普前导空格也顺带修好。未命中仍原样打出(含空格)。
    #[test]
    fn leading_and_trailing_whitespace_does_not_break_the_rules() {
        // 解析1:小写前缀 + 8 位大写序列号,两头带空格
        let (out, hit) = run(RULES, " ab12cd34EF12GH348001 ");
        assert_eq!(out, "EF12GH34");
        assert_eq!(hit, Some("联想D壳 二维码 解析 1"));

        // 解析2:SN(8)+MO(12),尾随换行也收
        let (out, hit) = run(RULES, " MP2QBFG2MPNXB4A2106T\n");
        assert_eq!(out, "MP2QBFG2");
        assert_eq!(hit, Some("联想D壳 二维码 解析 2"));

        // 华硕:尾空格不再挡命中
        let (out, hit) = run(RULES, "https://qs.asus.com/A1B2C3D4E5F6G7H8 ");
        assert_eq!(out, "A1B2C3D4E5F6G7H8");
        assert_eq!(hit, Some("华硕C壳/D壳 二维码 解析"));

        // 惠普:前导空格不再被捕获进输出
        let (out, hit) = run(RULES, " AB1234567X,CD12345#AB2");
        assert_eq!(out, "AB1234567X");
        assert_eq!(hit, Some("惠普D壳 DataMatrix 解析"));

        // 只有空白:没有规则命中,原样打出
        let (out, hit) = run(RULES, "   ");
        assert_eq!(out, "   ");
        assert_eq!(hit, None);
    }

    /// 每条规则自己的小开关:停用的那条不参与,下一条照常顶上。
    #[test]
    fn a_disabled_rule_is_skipped_and_the_next_one_runs() {
        let rules = [rule("停用的", ".*", "X"), rule("启用的", "^A", "B")];
        let compiled = compile(&rules);
        let on = |name: &str| name == "启用的";
        let (out, hit) = apply_with(&compiled, "A", &on);
        assert_eq!(out, "B");
        assert_eq!(hit, Some("启用的"));
    }

    #[test]
    fn baked_rules_all_compile() {
        assert_eq!(
            COMPILED.len(),
            RULES.len(),
            "a rule that does not compile is silently dropped from the scan path"
        );
        for entry in RULES {
            assert!(!entry.name.is_empty(), "every rule needs a name to show in the UI");
            assert!(!entry.pattern.is_empty());
        }
    }

}