use super::*;
use std::fs;

const MODS: [(u32, &str); 4] = [
    (MOD_CONTROL | MOD_ALT, "Ctrl + Alt"),
    (MOD_CONTROL | MOD_SHIFT, "Ctrl + Shift"),
    (MOD_ALT | MOD_SHIFT, "Alt + Shift"),
    (MOD_CONTROL | MOD_ALT | MOD_SHIFT, "Ctrl + Alt + Shift"),
];
fn keys() -> impl Iterator<Item = u8> {
    (b'A'..=b'Z').chain(b'0'..=b'9').chain(0x70..=0x7a)
}
fn key_label(key: u8) -> String {
    if key >= 0x70 {
        format!("F{}", key - 0x6f)
    } else {
        (key as char).to_string()
    }
}
#[derive(Clone, Copy, PartialEq, Debug)]
struct Combo {
    mods: u32,
    key: u8,
}
impl Combo {
    fn decode(bytes: &[u8]) -> Option<Self> {
        let &[mods, key] = bytes else { return None };
        (MODS.iter().any(|m| m.0 == mods as u32) && keys().any(|k| k == key)).then_some(Self {
            mods: mods as u32,
            key,
        })
    }
    fn label(self) -> String {
        let mods = MODS.iter().find(|m| m.0 == self.mods).unwrap().1;
        format!("{mods} + {}", key_label(self.key))
    }
}
pub struct Hotkey {
    h: HWND,
    path: PathBuf,
    combo: Combo,
    default: Combo,
    pub id: i32,
}
impl Hotkey {
    pub unsafe fn new(h: HWND, dir: &std::path::Path, lab: bool) -> Self {
        let path = dir.join("hotkey.dat");
        let default = Combo {
            mods: MODS[0].0,
            key: if lab { 0x77 } else { b'V' },
        };
        let combo = fs::read(&path)
            .ok()
            .as_deref()
            .and_then(Combo::decode)
            .unwrap_or(default);
        for (_, label) in MODS {
            SendDlgItemMessageW(h, 121, CB_ADDSTRING, 0, wide(label).as_ptr() as isize);
        }
        for key in keys() {
            SendDlgItemMessageW(
                h,
                122,
                CB_ADDSTRING,
                0,
                wide(&key_label(key)).as_ptr() as isize,
            );
        }
        let id = if RegisterHotKey(h, 1, combo.mods | MOD_NOREPEAT, combo.key as u32) != 0 {
            1
        } else {
            0
        };
        let this = Self {
            h,
            path,
            combo,
            default,
            id,
        };
        this.select();
        this
    }
    unsafe fn select(&self) {
        let m = MODS.iter().position(|m| m.0 == self.combo.mods).unwrap();
        let k = keys().position(|k| k == self.combo.key).unwrap();
        SendDlgItemMessageW(self.h, 121, CB_SETCURSEL, m, 0);
        SendDlgItemMessageW(self.h, 122, CB_SETCURSEL, k, 0);
    }
    pub fn label(&self) -> String {
        self.combo.label()
    }
    pub fn key(&self) -> i32 {
        self.combo.key as i32
    }
    pub unsafe fn apply(&mut self, reset: bool) -> String {
        let next = if reset {
            self.default
        } else {
            let m = SendDlgItemMessageW(self.h, 121, CB_GETCURSEL, 0, 0) as usize;
            let k = SendDlgItemMessageW(self.h, 122, CB_GETCURSEL, 0, 0) as usize;
            let (Some(&(mods, _)), Some(key)) = (MODS.get(m), keys().nth(k)) else {
                return "请选择组合键和主键".into();
            };
            Combo { mods, key }
        };
        if self.id == 0 || next != self.combo {
            // Reserve a different ID first so a conflict cannot disable the old shortcut.
            let new_id = if self.id == 1 { 2 } else { 1 };
            if RegisterHotKey(self.h, new_id, next.mods | MOD_NOREPEAT, next.key as u32) == 0 {
                self.select();
                let kept = if self.id == 0 {
                    "请换一组快捷键".into()
                } else {
                    format!("仍使用 {}", self.label())
                };
                return format!("{} 已被占用或不可用，{kept}", next.label());
            }
            if fs::write(&self.path, [next.mods as u8, next.key]).is_err() {
                UnregisterHotKey(self.h, new_id);
                self.select();
                return "无法保存设置，本次更改未生效".into();
            }
            if self.id != 0 {
                UnregisterHotKey(self.h, self.id);
            }
            self.id = new_id;
            self.combo = next;
        }
        self.select();
        format!("已启用 {}，按下后松开即可取手机文字", self.label())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn valid_combinations_only() {
        for (mods, _) in MODS {
            for key in keys() {
                assert_eq!(Combo::decode(&[mods as u8, key]), Some(Combo { mods, key }));
            }
        }
        for data in [&[][..], &[3], &[0, 86], &[3, 0x7b], &[3, 86, 0]] {
            assert!(Combo::decode(data).is_none());
        }
        assert_eq!(Combo::decode(&[3, 86]).unwrap().label(), "Ctrl + Alt + V");
    }
}
