use rustls::{
    pki_types::{CertificateDer, PrivatePkcs8KeyDer},
    ServerConfig,
};
use schannel::{
    cert_context::CertContext,
    cert_store::{CertAdd, Memory},
    RawPointer,
};
use std::{
    fs,
    io::{self, Result},
    path::Path,
    ptr::{null, null_mut},
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::LocalFree, Security::Cryptography::*, System::SystemInformation::GetSystemTime,
    },
};
use zeroize::{Zeroize, Zeroizing};

fn check(ok: i32) -> Result<()> {
    if ok == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}
pub fn hash(bytes: &[u8]) -> Result<[u8; 32]> {
    let mut out = [0; 32];
    if unsafe {
        BCryptHash(
            BCRYPT_SHA256_ALG_HANDLE,
            null(),
            0,
            bytes.as_ptr(),
            bytes.len() as u32,
            out.as_mut_ptr(),
            32,
        )
    } != 0
    {
        return Err(io::Error::other("SHA-256"));
    }
    Ok(out)
}
pub fn random() -> Result<[u8; 32]> {
    let mut out = [0; 32];
    if unsafe {
        BCryptGenRandom(
            null_mut(),
            out.as_mut_ptr(),
            32,
            BCRYPT_USE_SYSTEM_PREFERRED_RNG,
        )
    } != 0
    {
        return Err(io::Error::other("RNG"));
    }
    Ok(out)
}

// Same current-user DPAPI blobs as the .NET client. Never persist plaintext.
fn dpapi(data: &[u8], protect: bool) -> Result<Vec<u8>> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: data.len() as u32,
        pbData: data.as_ptr().cast_mut(),
    };
    let mut output = CRYPT_INTEGER_BLOB::default();
    unsafe {
        check(if protect {
            CryptProtectData(
                &input,
                null(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                null_mut(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        })?;
        let bytes = std::slice::from_raw_parts_mut(output.pbData, output.cbData as usize);
        let result = bytes.to_vec();
        bytes.zeroize();
        LocalFree(output.pbData.cast());
        Ok(result)
    }
}
pub fn load(path: &Path) -> Result<Vec<u8>> {
    dpapi(&fs::read(path)?, false)
}
pub fn save(path: &Path, data: &[u8]) -> Result<()> {
    let tmp = path.with_extension("bin.tmp");
    fs::write(&tmp, dpapi(data, true)?)?;
    fs::rename(tmp, path)
}

// Generate a local certificate once. Only the temporary key container that we
// successfully created is removed. No system certificate store is modified.
struct Container {
    provider: usize,
    name: Vec<u16>,
}
impl Drop for Container {
    fn drop(&mut self) {
        unsafe {
            CryptReleaseContext(self.provider, 0);
            let mut unused = 0;
            CryptAcquireContextW(
                &mut unused,
                self.name.as_ptr(),
                MS_ENH_RSA_AES_PROV_W,
                PROV_RSA_AES,
                CRYPT_DELETEKEYSET,
            );
        }
    }
}
fn new_pfx() -> Result<Vec<u8>> {
    let name: Vec<u16> = format!(
        "ClipNear-{:032x}\0",
        u128::from_le_bytes(random()?[..16].try_into().unwrap())
    )
    .encode_utf16()
    .collect();
    unsafe {
        let mut provider = 0;
        check(CryptAcquireContextW(
            &mut provider,
            name.as_ptr(),
            MS_ENH_RSA_AES_PROV_W,
            PROV_RSA_AES,
            CRYPT_NEWKEYSET | CRYPT_SILENT,
        ))?;
        let temp = Container { provider, name };
        let mut key = 0;
        check(CryptGenKey(
            provider,
            CALG_RSA_KEYX,
            (2048 << 16) | CRYPT_EXPORTABLE,
            &mut key,
        ))?;
        CryptDestroyKey(key);
        let mut subject = [0u8; 128];
        let mut blob = CRYPT_INTEGER_BLOB {
            cbData: 128,
            pbData: subject.as_mut_ptr(),
        };
        check(CertStrToNameW(
            X509_ASN_ENCODING,
            w!("CN=ClipNear"),
            CERT_X500_NAME_STR,
            null(),
            blob.pbData,
            &mut blob.cbData,
            null_mut(),
        ))?;
        let info = CRYPT_KEY_PROV_INFO {
            pwszContainerName: temp.name.as_ptr().cast_mut(),
            pwszProvName: MS_ENH_RSA_AES_PROV_W.cast_mut(),
            dwProvType: PROV_RSA_AES,
            dwKeySpec: AT_KEYEXCHANGE,
            ..Default::default()
        };
        let alg = CRYPT_ALGORITHM_IDENTIFIER {
            pszObjId: szOID_RSA_SHA256RSA.cast_mut(),
            ..Default::default()
        };
        let mut until = Default::default();
        GetSystemTime(&mut until);
        until.wYear += 10;
        until.wDay = until.wDay.min(28);
        let ptr =
            CertCreateSelfSignCertificate(provider, &blob, 0, &info, &alg, null(), &until, null());
        if ptr.is_null() {
            return Err(io::Error::last_os_error());
        }
        let cert = CertContext::from_ptr(ptr.cast());
        let mut store = Memory::new()?.into_store();
        store.add_cert(&cert, CertAdd::New)?;
        store.export_pkcs12("")
    }
}
pub fn certificate(dir: &Path) -> Result<(Vec<u8>, ServerConfig)> {
    let path = dir.join("pc.bin");
    let fresh = !path.try_exists()?;
    if fresh && dir.join("phone.bin").try_exists()? {
        return Err(io::Error::other("missing identity"));
    }
    let pfx = Zeroizing::new(if fresh { new_pfx()? } else { load(&path)? });
    let store = p12_keystore::KeyStore::from_pkcs12(&pfx, "", Default::default())
        .map_err(|_| io::Error::other("invalid PFX"))?;
    let (_, chain) = store
        .private_key_chain()
        .ok_or_else(|| io::Error::other("missing key"))?;
    let der = chain
        .certs()
        .first()
        .ok_or_else(|| io::Error::other("missing certificate"))?
        .as_der()
        .to_vec();
    // Android v0.1.2 negotiates TLS 1.2 only.
    #[allow(deprecated)]
    let config =
        ServerConfig::builder_with_provider(rustls::crypto::ring::default_provider().into())
            .with_protocol_versions(&[&rustls::version::TLS12])
            .map_err(io::Error::other)?
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(der.clone())],
                PrivatePkcs8KeyDer::from(chain.key().as_der().to_vec()).into(),
            )
            .map_err(|_| io::Error::other("TLS identity"))?;
    if fresh {
        save(&path, &pfx)?;
    }
    Ok((der, config))
}
#[cfg(test)]
mod tests {
    #[test]
    fn roundtrip() -> std::io::Result<()> {
        let dir = std::env::temp_dir().join(format!("clipnear-test-{}", std::process::id()));
        std::fs::create_dir(&dir)?;
        let a = super::certificate(&dir)?;
        let b = super::certificate(&dir)?;
        assert!(a.0 == b.0);
        std::fs::remove_file(dir.join("pc.bin"))?;
        std::fs::remove_dir(dir)
    }
}
