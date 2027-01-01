package run.halo.members.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebSearchClientTest {

    private final WebSearchClient client = new WebSearchClient();

    @Test
    void parseSo360KeepsRealMdurlAndDropsOwnJunkDomains() {
        String html = """
            <html><body>
            <ul>
              <li class="res-list">
                <h3><a href="https://www.so.com/link?m=abc" data-mdurl="https://www.applysquare.com/m_i-cn/S3450000113_js/?show_content=description">重庆市南开中学校史_学生数量-申请方</a></h3>
                <p>重庆市南开中学基本信息：在校学生 8000 余人</p>
              </li>
              <li class="res-list">
                <h3><a href="https://tv.360kan.com/s?q=x" data-mdurl="https://tv.360kan.com/s?q=x">南开中学短视频</a></h3>
              </li>
              <li class="res-list">
                <h3><a href="https://ranks.hao.360.com/?src=x" data-mdurl="https://ranks.hao.360.com/?src=x">29秒前更新换一换</a></h3>
              </li>
            </ul>
            </body></html>
            """;
        var hits = client.parseSo360(html);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).url()).contains("applysquare.com/m_i-cn");
        assertThat(hits.get(0).snippet()).contains("在校学生");
    }

    @Test
    void parseBaiduCandidatesHandlesRelativeRedirectLinks() {
        String html = """
            <div class="result c-container">
              <h3 class="t"><a href="/link?url=abc123">重庆市某中学校情简介</a></h3>
              <div class="c-abstract">现有在校学生 4200 人，教职工 300 人</div>
            </div>
            """;
        var hits = client.parseBaiduCandidates(html);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).url()).isEqualTo("https://www.baidu.com/link?url=abc123");
        assertThat(hits.get(0).snippet()).contains("4200");
    }

    @Test
    void decodesGbkAndUtf8Html() {
        byte[] gbk = "<html><head><meta charset=\"gb2312\"></head><body>在校生</body></html>"
            .getBytes(java.nio.charset.Charset.forName("GBK"));
        assertThat(WebSearchClient.decodeHtml(gbk)).contains("在校生");

        byte[] utf8 = "<html><body>在校学生</body></html>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(WebSearchClient.decodeHtml(utf8)).contains("在校学生");
    }

    @Test
    void relevanceScoringPrefersMatchingSchoolAndOfficialSites() {
        assertThat(WebSearchClient.longestCommonSubstringLength("重庆南开中学一个年级多少人", "重庆市南开中学"))
            .isEqualTo(4);
    }

    @Test
    void baiduMuPreferredOverRedirectAndShortVideoFiltered() {
        String html = """
            <div class="result c-container" mu="https://baike.baidu.com/item/%E5%8D%97%E5%BC%80">
              <h3 class="t"><a href="https://www.baidu.com/link?url=abc123">南开中学百科</a></h3>
              <span>在校学生 8000 人</span>
            </div>
            <div class="result c-container">
              <h3 class="t"><a href="https://www.douyin.com/video/123">南开短视频</a></h3>
            </div>
            <div class="result c-container">
              <h3 class="t"><a href="https://zhidao.baidu.com/question/1.html">知道问答</a></h3>
            </div>
            """;
        var hits = client.parseBaiduCandidates(html);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).url()).startsWith("https://baike.baidu.com/");
    }

    @Test
    void pinnedAddressKeepsHostnameForTlsSniAndRejectsTunneledPrivateIpv4() throws Exception {
        var pinned = WebSearchClient.pinnedAddress("www.example.edu",
            java.net.InetAddress.getByName("93.184.216.34"), 443);
        // 连接的 IP 固定，但 SNI/证书校验仍使用原始域名（HALO-056）
        assertThat(pinned.getAddress().getHostAddress()).isEqualTo("93.184.216.34");
        assertThat(pinned.getHostString()).isEqualTo("www.example.edu");
        assertThat(pinned.getPort()).isEqualTo(443);

        // 2002:7f00:0001:: 内嵌 127.0.0.1；2001:0:...:7f000001 内嵌 127.0.0.1 取反
        assertThat(WebSearchClient.isPublicAddress(
            java.net.InetAddress.getByName("2002:7f00:1::1"))).isFalse();
        assertThat(WebSearchClient.isPublicAddress(
            java.net.InetAddress.getByName("2001:0::80ff:fffe"))).isFalse();
        assertThat(WebSearchClient.isPublicAddress(
            java.net.InetAddress.getByName("2002:5db8:d822::1"))).isTrue();
    }

    @Test
    void extractsJsRedirectTarget() {
        assertThat(WebSearchClient.extractJsRedirect("<script>window.location.replace('https://www.cqu.edu.cn/a.htm')</script>"))
            .isEqualTo("https://www.cqu.edu.cn/a.htm");
        assertThat(WebSearchClient.extractJsRedirect("<meta http-equiv='refresh' content='0; URL=https://a.edu.cn/'>"))
            .isEqualTo("https://a.edu.cn/");
    }
}
