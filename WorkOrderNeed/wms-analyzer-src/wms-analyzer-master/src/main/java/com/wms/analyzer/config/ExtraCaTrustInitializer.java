package com.wms.analyzer.config;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import javax.annotation.PostConstruct;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 启动时把 {@code certs/} 目录里的证书<b>追加</b>到信任链里。
 *
 * <p>解决内网 GitLab 用自签证书时 {@code unable to find valid certification path} 的问题：
 * 不用再往每台服务器的 JDK 信任库里 {@code keytool} 导一遍，把证书文件放进服务目录的 {@code certs/}
 * 重启即可（打包时 {@code mvn package} 会自动把 {@code certs/} 复制到 jar 旁边）。
 *
 * <p>安全边界（三条，别改坏）：
 * <ol>
 *   <li><b>只做加法</b>：JDK 默认的信任管理器仍然参与校验，本类只是"再多认几张证书"，
 *       不会替换、更不会关闭证书校验；</li>
 *   <li><b>只认显式文件</b>：只读取 {@code app.security.extra-ca-dir} 目录下后缀为
 *       {@code .crt/.cer/.pem} 的文件，不会去扫别的地方；</li>
 *   <li><b>可关闭 + 有日志</b>：{@code app.security.trust-extra-ca=false} 即回到 JDK 默认行为；
 *       每次启动都会把"实际信任了哪些文件"打进日志。</li>
 * </ol>
 *
 * <p>注意：本类解决的是"证书不被信任"。如果连的主机名和证书里的 CN/SAN 对不上（例如用 IP 访问），
 * 那是主机名校验失败，加信任也救不了，得改用证书上的域名访问。
 */
@Component
public class ExtraCaTrustInitializer {

    private static final Logger log = LoggerFactory.getLogger(ExtraCaTrustInitializer.class);

    private final AppProperties props;

    public ExtraCaTrustInitializer(AppProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void install() {
        if (!props.getSecurity().isTrustExtraCa()) {
            log.info("未启用 certs/ 目录自动信任（app.security.trust-extra-ca=false），按 JDK 默认信任库校验");
            return;
        }
        Path dir = Paths.get(props.getSecurity().getExtraCaDir()).toAbsolutePath().normalize();
        List<File> certFiles = listCertFiles(dir);
        if (certFiles.isEmpty()) {
            log.info("证书目录 {} 里没有证书文件（.crt/.cer/.pem），按 JDK 默认信任库校验", dir);
            return;
        }

        try {
            // 只装 certs/ 里的证书，装成一个独立的信任源
            KeyStore extraStore = KeyStore.getInstance(KeyStore.getDefaultType());
            extraStore.load(null, null);
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            int count = 0;
            for (File f : certFiles) {
                try (InputStream in = new FileInputStream(f)) {
                    for (Certificate c : factory.generateCertificates(in)) {
                        extraStore.setCertificateEntry("extra-ca-" + (count++), c);
                    }
                } catch (Exception e) {
                    log.warn("证书文件解析失败，已跳过 {}：{}", f.getName(), e.getMessage());
                }
            }
            if (count == 0) {
                log.warn("证书目录 {} 里没有解析出可用证书，按 JDK 默认信任库校验", dir);
                return;
            }

            List<X509TrustManager> managers = new ArrayList<X509TrustManager>();
            // 1) JDK 默认信任管理器（用 null 初始化 = 使用 JDK 自己的信任库）
            addManagers(managers, null);
            // 2) certs/ 目录里的证书
            addManagers(managers, extraStore);

            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new CompositeTrustManager(managers)}, null);
            SSLContext.setDefault(ctx);
            HttpsURLConnection.setDefaultSSLSocketFactory(ctx.getSocketFactory());

            List<String> names = new ArrayList<String>();
            for (File f : certFiles) {
                names.add(f.getName());
            }
            log.info("已把 {} 个证书追加到信任链（来源 {}）：{}", count, dir, join(names));
        } catch (Exception e) {
            log.error("装配 certs/ 额外信任证书失败，继续按 JDK 默认信任库校验", e);
        }
    }

    private static void addManagers(List<X509TrustManager> out, KeyStore store) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                out.add((X509TrustManager) tm);
            }
        }
    }

    private static List<File> listCertFiles(Path dir) {
        List<File> out = new ArrayList<File>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile).filter(ExtraCaTrustInitializer::looksLikeCert)
                    .sorted().forEach(p -> out.add(p.toFile()));
        } catch (Exception e) {
            log.warn("读取证书目录失败 {}：{}", dir, e.getMessage());
        }
        return out;
    }

    private static boolean looksLikeCert(Path p) {
        String n = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".crt") || n.endsWith(".cer") || n.endsWith(".pem");
    }

    private static String join(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(s);
        }
        return sb.toString();
    }

    /**
     * 组合信任管理器：任意一个信任源认可即通过。
     *
     * <p>默认信任管理器排在前面，所以 JDK 原来就信任的证书行为完全不变，
     * 只有在它拒绝时才轮到 certs/ 目录里的证书。
     */
    private static class CompositeTrustManager implements X509TrustManager {

        private final List<X509TrustManager> delegates;

        CompositeTrustManager(List<X509TrustManager> delegates) {
            this.delegates = delegates;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            CertificateException last = null;
            for (X509TrustManager tm : delegates) {
                try {
                    tm.checkClientTrusted(chain, authType);
                    return;
                } catch (CertificateException e) {
                    last = e;
                }
            }
            throw last == null ? new CertificateException("没有信任源认可该客户端证书") : last;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            CertificateException last = null;
            for (X509TrustManager tm : delegates) {
                try {
                    tm.checkServerTrusted(chain, authType);
                    return;
                } catch (CertificateException e) {
                    last = e;
                }
            }
            throw last == null ? new CertificateException("没有信任源认可该服务端证书") : last;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            List<X509Certificate> all = new ArrayList<X509Certificate>();
            for (X509TrustManager tm : delegates) {
                X509Certificate[] issuers = tm.getAcceptedIssuers();
                if (issuers != null) {
                    for (X509Certificate c : issuers) {
                        all.add(c);
                    }
                }
            }
            return all.toArray(new X509Certificate[all.size()]);
        }
    }
}
