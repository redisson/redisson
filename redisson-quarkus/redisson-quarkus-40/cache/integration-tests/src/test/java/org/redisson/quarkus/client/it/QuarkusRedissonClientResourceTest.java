package org.redisson.quarkus.client.it;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

import org.junit.jupiter.api.Test;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;

@QuarkusTest
@WithTestResource(RedisTestResource.class)
public class QuarkusRedissonClientResourceTest {

    @Test
    public void testCacheResult() {
        given()
                .when().get("/quarkus-redisson-client/cacheResult")
                .then()
                .statusCode(200)
                .body(is("true"));
    }

}
