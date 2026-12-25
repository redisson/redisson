package org.redisson.config;

import mockit.Invocation;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Test;
import org.redisson.codec.JsonJackson3Codec;
import org.redisson.codec.JsonJacksonCodec;
import org.redisson.codec.Kryo5Codec;
import org.redisson.client.codec.Codec;
import org.yaml.snakeyaml.composer.ComposerException;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

public class ConfigSupportTest {

    @Test
    public void testParsingLiteral() throws IOException {
        mockHostEnv("1.1.1.1", null);
        SingleServerConfig config = mkConfig("127.0.0.1");
        
        assertEquals("redis://127.0.0.1", config.getAddress());
    }
    
    @Test
    public void testParsingEnv() throws IOException {
        mockHostEnv("1.1.1.1", null);
        SingleServerConfig config = mkConfig("${REDIS_HOST}");
        
        assertEquals("redis://1.1.1.1", config.getAddress());
    }

    @Test
    public void testParsingProperty() throws IOException {
        mockHostProperty("1.1.1.1", null);
        SingleServerConfig config = mkConfig("${REDIS_HOST}");

        assertEquals("redis://1.1.1.1", config.getAddress());
    }
    
    @Test
    public void testParsingEnv2() throws IOException {
        mockHostEnv("1.1.1.1", "6379");
        SingleServerConfig config = mkConfig("${REDIS_HOST}:${REDIS_PORT}");

        assertEquals("redis://1.1.1.1:6379", config.getAddress());
    }

    @Test
    public void testParsingProperty2() throws IOException {
        mockHostProperty("1.1.1.1", "6379");
        SingleServerConfig config = mkConfig("${REDIS_HOST}:${REDIS_PORT}");

        assertEquals("redis://1.1.1.1:6379", config.getAddress());
    }

    @Test
    public void testParsingEnv_envMissing() throws IOException {
        final SingleServerConfig config = mkConfig("${REDIS_URI}");

        assertEquals("redis://${REDIS_URI}", config.getAddress());
    }
    
    @Test
    public void testParsingDefault_envPresent() throws IOException {
        mockHostEnv("11.0.0.1", null);
        SingleServerConfig config = mkConfig("${REDIS_HOST:-10.0.0.1}");
        
        assertEquals("redis://11.0.0.1", config.getAddress());
    }

    @Test
    public void testParsingDefault_propertyPresent() throws IOException {
        mockHostProperty("11.0.0.1", null);
        SingleServerConfig config = mkConfig("${REDIS_HOST:-10.0.0.1}");

        assertEquals("redis://11.0.0.1", config.getAddress());
    }
    
    @Test
    public void testParsingDefault_envPresent2() throws IOException {
        mockHostEnv("11.0.0.1", "1234");
        SingleServerConfig config = mkConfig("${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}");

        assertEquals("redis://11.0.0.1:1234", config.getAddress());
    }

    @Test
    public void testParsingDefault_propertyPresent2() throws IOException {
        mockHostProperty("11.0.0.1", "1234");
        SingleServerConfig config = mkConfig("${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}");

        assertEquals("redis://11.0.0.1:1234", config.getAddress());
    }
    
    @Test
    public void testParsingDefault_envMissing() throws IOException {
        SingleServerConfig config = mkConfig("${REDIS_URI:-10.0.0.1}");
        
        assertEquals("redis://10.0.0.1", config.getAddress());
    }
    
    @Test
    public void testParsingDefault_envMissing2() throws IOException {
        SingleServerConfig config = mkConfig("${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}");

        assertEquals("redis://127.0.0.1:6379", config.getAddress());
    }

    @Test
    public void testParsingDefaultPeriod_propertyPresent2() throws IOException {
        mockHostProperty("11.0.0.1", "1234");
        SingleServerConfig config = mkConfig("${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}");

        assertEquals("redis://11.0.0.1:1234", config.getAddress());
    }

    @Test
    public void testParsingDefaultPeriod_envMissing() throws IOException {
        SingleServerConfig config = mkConfig("${REDIS_HOST:-127.0.0.1}:${REDIS_PORT:-6379}");

        assertEquals("redis://127.0.0.1:6379", config.getAddress());
    }
    
    private SingleServerConfig mkConfig(String authorityValue) throws IOException {
        String config = "singleServerConfig:\n  address: redis://" + authorityValue;
        return new ConfigSupport().fromYAML(config, Config.class).getSingleServerConfig();
    }

    @Test
    public void testKryo5CodecUseReferences() throws Exception {
        String yaml = "codec: !<org.redisson.codec.Kryo5Codec> {useReferences: true}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(Kryo5Codec.class);
        assertThat(readUseReferences((Kryo5Codec) config.getCodec())).isTrue();
    }

    @Test
    public void testKryo5CodecUseReferencesDefault() throws Exception {
        String yaml = "codec: !<org.redisson.codec.Kryo5Codec> {}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(Kryo5Codec.class);
        assertThat(readUseReferences((Kryo5Codec) config.getCodec())).isFalse();
    }

    @Test
    public void testCustomCodec() throws Exception {
        String yaml = "codec: !<org.example.codec.YamlTestCodec> {}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(org.example.codec.YamlTestCodec.class);
    }

    @Test
    public void testCustomNameMapper() throws Exception {
        String yaml = "singleServerConfig:\n"
                + "  address: redis://127.0.0.1\n"
                + "  nameMapper: !<org.example.codec.YamlTestNameMapper> {}";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getSingleServerConfig().getNameMapper())
                .isInstanceOf(org.example.codec.YamlTestNameMapper.class);
    }

    @Test
    public void testArbitraryClassTag() {
        String yaml = "!!java.lang.StringBuilder {}";

        assertThatThrownBy(() -> new ConfigSupport().fromYAML(yaml, Config.class))
                .isInstanceOf(ComposerException.class)
                .hasMessageContaining("Global tag is not allowed");
    }

    @Test
    public void testArbitraryClassTagInProperty() {
        String yaml = "codec: !<java.lang.StringBuilder> {}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        assertThatThrownBy(() -> new ConfigSupport().fromYAML(yaml, Config.class))
                .isInstanceOf(ComposerException.class)
                .hasMessageContaining("Global tag is not allowed");
    }

    private static boolean readUseReferences(Kryo5Codec codec) throws Exception {
        java.lang.reflect.Field field = Kryo5Codec.class.getDeclaredField("useReferences");
        field.setAccessible(true);
        return field.getBoolean(codec);
    }

    @Test
    public void testJsonJacksonCodecAllowedClasses() throws Exception {
        String yaml = "codec: !<org.redisson.codec.JsonJacksonCodec> {allowedClasses: [org.redisson.Foo, org.redisson.Bar]}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(JsonJacksonCodec.class);
        assertThat(readAllowedClasses(config.getCodec())).containsExactlyInAnyOrder("org.redisson.Foo", "org.redisson.Bar");
    }

    @Test
    public void testJsonJacksonCodecAllowedClassesDefault() throws Exception {
        String yaml = "codec: !<org.redisson.codec.JsonJacksonCodec> {}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(JsonJacksonCodec.class);
        assertThat(readAllowedClasses(config.getCodec())).isEmpty();
    }

    @Test
    public void testJsonJackson3CodecAllowedClasses() throws Exception {
        String yaml = "codec: !<org.redisson.codec.JsonJackson3Codec> {allowedClasses: [org.redisson.Foo]}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(JsonJackson3Codec.class);
        assertThat(readAllowedClasses(config.getCodec())).containsExactly("org.redisson.Foo");
    }

    @Test
    public void testJsonJackson3CodecAllowedClassesDefault() throws Exception {
        String yaml = "codec: !<org.redisson.codec.JsonJackson3Codec> {}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getCodec()).isInstanceOf(JsonJackson3Codec.class);
        assertThat(readAllowedClasses(config.getCodec())).isEmpty();
    }

    @Test
    public void testJsonJacksonCodecAllowedClassesMergeKey() throws Exception {
        String yaml = "codec: !<org.redisson.codec.JsonJacksonCodec>\n"
                + "  <<: {allowedClasses: [org.redisson.Foo]}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(readAllowedClasses(config.getCodec())).containsExactly("org.redisson.Foo");
    }

    @Test
    public void testJsonJacksonCodecUnknownSettingIsRejected() {
        String yaml = "codec: !<org.redisson.codec.JsonJacksonCodec> {allowedClass: [org.redisson.Foo]}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        assertThatThrownBy(() -> new ConfigSupport().fromYAML(yaml, Config.class))
                .hasMessageContaining("allowedClass");
    }

    @Test
    public void testJsonJacksonCodecNonListAllowedClassesIsRejected() {
        String yaml = "codec: !<org.redisson.codec.JsonJacksonCodec> {allowedClasses: org.redisson.Foo}\n"
                + "singleServerConfig:\n  address: redis://127.0.0.1";

        assertThatThrownBy(() -> new ConfigSupport().fromYAML(yaml, Config.class))
                .hasMessageContaining("allowedClasses");
    }

    @Test
    public void testAvailabilityZoneReadMode() throws IOException {
        String yaml = "clusterServersConfig:\n"
                + "  nodeAddresses:\n"
                + "  - \"redis://127.0.0.1:7000\"\n"
                + "  readMode: \"AZ_AFFINITY_SLAVES_AND_MASTER\"\n"
                + "  clientAvailabilityZone: \"Uocm:PHX-AD-1\"\n";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);

        assertThat(config.getClusterServersConfig().getReadMode()).isEqualTo(ReadMode.AZ_AFFINITY_SLAVES_AND_MASTER);
        assertThat(config.getClusterServersConfig().getClientAvailabilityZone()).isEqualTo("Uocm:PHX-AD-1");

        Config roundTrip = new ConfigSupport().fromYAML(config.toYAML(), Config.class);
        assertThat(roundTrip.getClusterServersConfig().getReadMode()).isEqualTo(ReadMode.AZ_AFFINITY_SLAVES_AND_MASTER);
        assertThat(roundTrip.getClusterServersConfig().getClientAvailabilityZone()).isEqualTo("Uocm:PHX-AD-1");
    }

    @Test
    public void testDeprecatedRetryIntervalIsRead() {
        String yaml = "singleServerConfig:\n"
                + "  address: \"redis://127.0.0.1:6379\"\n"
                + "  retryInterval: 1500\n";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);
        assertThat(config.getSingleServerConfig().getRetryDelay().calcDelay(0)).isEqualTo(Duration.ofMillis(1500));

        Config caseInsensitive = new ConfigSupport(true).fromYAML(yaml, Config.class);
        assertThat(caseInsensitive.getSingleServerConfig().getRetryDelay().calcDelay(0)).isEqualTo(Duration.ofMillis(1500));
    }

    @Test
    public void testUnknownProperty() {
        String yaml = "singleServerConfig:\n"
                + "  address: \"redis://127.0.0.1:6379\"\n"
                + "  retryIntervall: 1500\n";

        Config config = new ConfigSupport().fromYAML(yaml, Config.class);
        assertThat(config.getSingleServerConfig().getAddress()).isEqualTo("redis://127.0.0.1:6379");

        assertThatThrownBy(() -> new ConfigSupport(true).fromYAML(yaml, Config.class))
                .hasStackTraceContaining("Unable to find property 'retryIntervall'");
    }

    @Test
    public void testDerivedFlagIsSkipped() {
        String yaml = "singleConfig: false\n"
                + "singleServerConfig:\n"
                + "  address: \"redis://127.0.0.1:6379\"\n";

        assertThat(new ConfigSupport().fromYAML(yaml, Config.class).isSingleConfig()).isTrue();
        assertThat(new ConfigSupport(true).fromYAML(yaml, Config.class).isSingleConfig()).isTrue();
    }

    @Test
    public void testDelayStrategiesRoundTrip() throws IOException {
        Config config = new Config();
        config.useSingleServer()
                .setAddress("redis://127.0.0.1:6379")
                .setRetryDelay(new ConstantDelay(Duration.ofMillis(1500)))
                .setReconnectionDelay(new FullJitterDelay(Duration.ofMillis(200), Duration.ofSeconds(3)));

        SingleServerConfig single = new ConfigSupport().fromYAML(config.toYAML(), Config.class).getSingleServerConfig();
        assertThat(((ConstantDelay) single.getRetryDelay()).getDelay()).isEqualTo(Duration.ofMillis(1500));
        FullJitterDelay full = (FullJitterDelay) single.getReconnectionDelay();
        assertThat(full.getBaseDelay()).isEqualTo(Duration.ofMillis(200));
        assertThat(full.getMaxDelay()).isEqualTo(Duration.ofSeconds(3));

        config.useSingleServer().setRetryDelay(new DecorrelatedJitterDelay(Duration.ofMillis(300), Duration.ofSeconds(4)));

        DecorrelatedJitterDelay decorrelated = (DecorrelatedJitterDelay) new ConfigSupport()
                .fromYAML(config.toYAML(), Config.class).getSingleServerConfig().getRetryDelay();
        assertThat(decorrelated.getBaseDelay()).isEqualTo(Duration.ofMillis(300));
        assertThat(decorrelated.getMaxDelay()).isEqualTo(Duration.ofSeconds(4));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> readAllowedClasses(Codec codec) throws Exception {
        java.lang.reflect.Field field = codec.getClass().getDeclaredField("allowedClasses");
        field.setAccessible(true);
        return (Set<String>) field.get(codec);
    }
    
    private void mockHostEnv(String host, String port) {
        new MockUp<System>() {
            @Mock
            String getenv(Invocation inv, String name) {
                switch (name) {
                    case "REDIS_HOST":
                        return host;
                    case "REDIS_PORT":
                        return port;
                    default:
                        return inv.proceed(name);
                }
            }
        };
    }

    private void mockHostProperty(String host, String port) {
        MockUp<System> m = new MockUp<System>() {
            @Mock
            String getProperty(Invocation inv, String name, String def) {
                switch (name) {
                    case "REDIS_HOST":
                        return host;
                    case "REDIS_PORT":
                        return port;
                    default:
                        return inv.proceed(name, def);
                }
            }
        };
    }

}
