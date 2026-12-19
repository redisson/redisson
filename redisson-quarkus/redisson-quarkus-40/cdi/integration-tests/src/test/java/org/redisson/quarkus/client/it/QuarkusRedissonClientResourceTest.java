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
    public void testRemoteService() {
        given()
                .when().get("/quarkus-redisson-client/remoteService")
                .then()
                .statusCode(200)
                .body(is("executed"));
    }

    @Test
    public void testMap() {
        given()
                .when().get("/quarkus-redisson-client/map")
                .then()
                .statusCode(200)
                .body(is("2"));
    }

    @Test
    public void testPingAll() {
        given()
                .when().get("/quarkus-redisson-client/pingAll")
                .then()
                .statusCode(200)
                .body(is("OK"));
    }

    @Test
    public void testBucket() {
        given()
                .when().get("/quarkus-redisson-client/bucket")
                .then()
                .statusCode(200)
                .body(is("world"));
    }

    @Test
    public void testDeleteBucket() {
        given()
                .when().get("/quarkus-redisson-client/delBucket")
                .then()
                .statusCode(200)
                .body(is("true"));
    }

//    @Test
//    public void testExecuteTask() {
//        given()
//                .when().get("/quarkus-redisson-client/executeTask")
//                .then()
//                .statusCode(200)
//                .body(is("hello"));
//    }

}
