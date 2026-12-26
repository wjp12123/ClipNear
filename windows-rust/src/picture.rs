use image::{ImageDecoder, ImageEncoder, ImageFormat, ImageReader};
use std::io::Cursor;
use windows_sys::core::w;
use windows_sys::Win32::{
    Foundation::{GlobalFree, HWND},
    System::{DataExchange::*, Memory::*},
};

pub const MAX: usize = 20 * 1024 * 1024;
const PIXELS: usize = 24_000_000;
fn bounds(width: usize, height: usize) -> Result<(), u8> {
    if width == 0 || height == 0 || width > 12000 || height > 12000 || width * height > PIXELS {
        Err(10)
    } else {
        Ok(())
    }
}
pub struct Picture {
    pub data: Vec<u8>,
    pub dib: Vec<u8>,
    pub size: (u32, u32),
}
pub fn decode(data: Vec<u8>) -> Result<Picture, u8> {
    if data.len() > MAX {
        return Err(10);
    }
    let fmt = image::guess_format(&data).map_err(|_| 9u8)?;
    if !matches!(fmt, ImageFormat::Png | ImageFormat::Jpeg) {
        return Err(9);
    }
    let reader = || ImageReader::with_format(Cursor::new(data.as_slice()), fmt);
    let (width, height) = reader().into_dimensions().map_err(|_| 9u8)?;
    bounds(width as usize, height as usize)?;
    let mut reader = reader();
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(192 * 1024 * 1024);
    reader.limits(limits);
    let mut decoder = reader.into_decoder().map_err(|_| 9u8)?;
    let orientation = decoder
        .orientation()
        .unwrap_or(image::metadata::Orientation::NoTransforms);
    let mut decoded = image::DynamicImage::from_decoder(decoder).map_err(|_| 9u8)?;
    if fmt == ImageFormat::Jpeg {
        decoded.apply_orientation(orientation)
    }
    let (width, height) = (decoded.width(), decoded.height());
    let mut rgba = decoded.into_rgba8().into_raw();
    // Top-down CF_DIBV5 with explicit RGBA masks, plus native PNG for transparency.
    let mut dib = vec![0u8; 124];
    for (off, val) in [
        (0, 124),
        (4, width),
        (8, (-(height as i32)) as u32),
        (12, 0x200001),
        (16, 3),
        (20, rgba.len() as u32),
        (40, 0xff0000),
        (44, 0xff00),
        (48, 0xff),
        (52, 0xff000000),
        (56, 0x73524742),
        (108, 4),
    ] {
        dib[off..off + 4].copy_from_slice(&val.to_le_bytes());
    }
    for pixel in rgba.chunks_exact_mut(4) {
        pixel.swap(0, 2)
    }
    dib.append(&mut rgba);
    Ok(Picture {
        data,
        dib,
        size: (width, height),
    })
}

fn dib_png(bytes: &[u8]) -> Result<Vec<u8>, u8> {
    if bytes.len() < 40 {
        return Err(9);
    }
    let field = |o: usize| u32::from_le_bytes(bytes[o..o + 4].try_into().unwrap());
    let header = field(0) as usize;
    let width = field(4) as usize;
    let rows = field(8) as i32;
    let height = rows.unsigned_abs() as usize;
    bounds(width, height)?;
    let bpp = match field(12) {
        0x180001 => 3,
        0x200001 => 4,
        _ => return Err(9),
    };
    if !matches!(header, 40 | 108 | 124) || field(32) != 0 {
        return Err(9);
    }
    let alpha = match field(16) {
        0 => false,
        3 if bpp == 4
            && bytes.len() >= 56
            && field(40) == 0xff0000
            && field(44) == 0xff00
            && field(48) == 0xff =>
        {
            header >= 108 && field(52) == 0xff000000
        }
        _ => return Err(9),
    };
    let start = if header == 40 && field(16) == 3 {
        52
    } else {
        header
    };
    let stride = (width * bpp + 3) & !3;
    let pixels = bytes.get(start..start + stride * height).ok_or(9u8)?;
    let mut rgba = Vec::with_capacity(width * height * 4);
    for y in 0..height {
        let row = if rows > 0 { height - 1 - y } else { y };
        for p in pixels[row * stride..row * stride + width * bpp].chunks_exact(bpp) {
            rgba.extend_from_slice(&[p[2], p[1], p[0], if alpha { p[3] } else { 255 }]);
        }
    }
    let mut buf = Vec::new();
    image::codecs::png::PngEncoder::new(&mut buf)
        .write_image(
            &rgba,
            width as u32,
            height as u32,
            image::ExtendedColorType::Rgba8,
        )
        .map_err(|_| 9u8)?;
    if buf.len() > MAX {
        return Err(10);
    }
    Ok(buf)
}

unsafe fn bytes(format: u32, limit: usize) -> Result<Vec<u8>, u8> {
    let h = GetClipboardData(format);
    if h.is_null() {
        return Err(4);
    }
    let n = GlobalSize(h);
    if n == 0 || n > limit {
        return Err(10);
    }
    let p = GlobalLock(h).cast::<u8>();
    if p.is_null() {
        return Err(4);
    }
    let result = std::slice::from_raw_parts(p, n).to_vec();
    GlobalUnlock(h);
    Ok(result)
}
pub enum Source {
    Png(Vec<u8>),
    Dib(Vec<u8>),
}
impl Source {
    pub fn encode(self) -> Result<Vec<u8>, u8> {
        match self {
            Self::Dib(raw) => dib_png(&raw),
            Self::Png(data) => decode(data).map(|p| p.data),
        }
    }
}
pub unsafe fn read_open() -> Result<Source, u8> {
    let png = RegisterClipboardFormatW(w!("PNG"));
    if png != 0 && IsClipboardFormatAvailable(png) != 0 {
        let data = bytes(png, MAX)?;
        return Ok(Source::Png(data));
    }
    for id in [17, 8] {
        if IsClipboardFormatAvailable(id) != 0 {
            return bytes(id, PIXELS * 4 + 4096).map(Source::Dib);
        }
    }
    Err(3)
}

unsafe fn alloc(data: &[u8]) -> *mut std::ffi::c_void {
    let h = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, data.len());
    if !h.is_null() {
        let p = GlobalLock(h);
        if p.is_null() {
            GlobalFree(h);
            return std::ptr::null_mut();
        }
        std::ptr::copy_nonoverlapping(data.as_ptr(), p.cast(), data.len());
        GlobalUnlock(h);
    }
    h
}
unsafe fn put(id: u32, h: *mut std::ffi::c_void) -> bool {
    if h.is_null() {
        return false;
    }
    if SetClipboardData(id, h).is_null() {
        GlobalFree(h);
        return false;
    }
    true
}
pub struct Backup {
    pub sequence: u32,
    text: Option<Vec<u8>>,
}
pub unsafe fn backup() -> Option<Backup> {
    if OpenClipboard(std::ptr::null_mut()) == 0 {
        return None;
    }
    let mut id = EnumClipboardFormats(0);
    let mut simple = true;
    while id != 0 {
        if !matches!(id, 1 | 7 | 13 | 16) {
            simple = false;
            break;
        }
        id = EnumClipboardFormats(id);
    }
    let text = if simple && IsClipboardFormatAvailable(13) != 0 {
        bytes(13, 1024 * 1024).ok()
    } else {
        None
    };
    let sequence = GetClipboardSequenceNumber();
    CloseClipboard();
    Some(Backup { sequence, text })
}
impl Backup {
    pub fn restorable(&self) -> bool {
        self.text.is_some()
    }
    pub unsafe fn write(self, h: HWND, image: &Picture) -> Option<u32> {
        let dib = alloc(&image.dib);
        if dib.is_null() {
            return None;
        }
        if OpenClipboard(h) == 0 {
            GlobalFree(dib);
            return None;
        }
        if GetClipboardSequenceNumber() != self.sequence || EmptyClipboard() == 0 {
            GlobalFree(dib);
            CloseClipboard();
            return None;
        }
        let ok = put(17, dib);
        if ok {
            if image.data.starts_with(b"\x89PNG") {
                let id = RegisterClipboardFormatW(w!("PNG"));
                if id != 0 {
                    put(id, alloc(&image.data));
                }
            }
            let id = RegisterClipboardFormatW(w!("ExcludeClipboardContentFromMonitorProcessing"));
            if id != 0 {
                put(id, alloc(&[1u8; 4]));
            }
        } else if let Some(text) = &self.text {
            put(13, alloc(text));
        }
        CloseClipboard();
        let seq = GetClipboardSequenceNumber();
        if !ok || GetClipboardOwner() != h {
            return None;
        }
        if let Some(text) = self.text {
            let hwnd = h as usize;
            std::thread::spawn(move || {
                std::thread::sleep(std::time::Duration::from_millis(1800));
                let owner = hwnd as HWND;
                if !owner.is_null() && seq != 0 && unsafe { OpenClipboard(owner) } != 0 {
                    unsafe {
                        if GetClipboardSequenceNumber() == seq && GetClipboardOwner() == owner {
                            let old = alloc(&text);
                            if !old.is_null() {
                                if EmptyClipboard() != 0 {
                                    put(13, old);
                                } else {
                                    GlobalFree(old);
                                }
                            }
                        }
                        CloseClipboard();
                    }
                }
            });
        }
        Some(seq)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn phone_jpeg_orientation() {
        let mut jpeg = vec![];
        image::codecs::jpeg::JpegEncoder::new(&mut jpeg)
            .encode(&[125; 6], 2, 1, image::ExtendedColorType::Rgb8)
            .unwrap();
        assert_eq!(decode(jpeg.clone()).unwrap().size, (2, 1));
        let mut segment=b"\xff\xe1\x00\x22Exif\0\0II\x2a\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0\x06\0\0\0\0\0\0\0".to_vec();
        jpeg.splice(2..2, segment.drain(..));
        assert_eq!(decode(jpeg).unwrap().size, (1, 2));
    }
    #[test]
    fn full_hd_and_limits() {
        let mut dib = vec![0; 40 + 1920 * 1080 * 4];
        dib[0] = 40;
        dib[4..8].copy_from_slice(&1920i32.to_le_bytes());
        dib[8..12].copy_from_slice(&1080i32.to_le_bytes());
        dib[12] = 1;
        dib[14] = 32;
        let img = decode(dib_png(&dib).unwrap()).unwrap();
        assert_eq!(img.size, (1920, 1080));
        assert_eq!(img.dib.len(), 124 + 1920 * 1080 * 4);
        assert!(
            bounds(6000, 4000).is_ok() && bounds(6000, 4001).is_err() && bounds(12001, 1).is_err()
        );
        assert!(decode(vec![0; MAX + 1]).is_err());
    }
    #[test]
    fn alpha_roundtrip() {
        let mut dib = vec![0; 44];
        dib[0] = 40;
        dib[4] = 1;
        dib[8] = 1;
        dib[12] = 1;
        dib[14] = 24;
        dib[40..].copy_from_slice(&[1, 2, 3, 0]);
        let mut p = decode(dib_png(&dib).unwrap()).unwrap();
        assert_eq!(&p.dib[124..], &[1, 2, 3, 255]);
        p.dib[127] = 77;
        let again = decode(dib_png(&p.dib).unwrap()).unwrap();
        assert_eq!(&again.dib[124..], &[1, 2, 3, 77]);
        assert!(dib_png(&dib[..43]).is_err());
        dib[6] = 255;
        assert!(dib_png(&dib).is_err());
        assert!(decode(vec![0; 24]).is_err());
    }
}
