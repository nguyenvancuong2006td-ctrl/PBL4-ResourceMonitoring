package com.pbl4.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@SpringBootApplication
public class ServerApplication {

    public static void main(String[] args) {

        // Khung hình đã là JPEG (đã nén), nén thêm bằng permessage-deflate
        // chỉ tốn CPU và thêm độ trễ cho mỗi khung gửi tới trình duyệt.
        // Phải đặt trước khi Tomcat khởi động.
        System.setProperty(
                "org.apache.tomcat.websocket.DISABLE_BUILTIN_EXTENSIONS",
                "true"
        );

        SpringApplication.run(
                ServerApplication.class,
                args
        );
    }
}