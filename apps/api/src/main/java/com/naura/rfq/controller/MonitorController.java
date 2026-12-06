package com.naura.rfq.controller;

import com.naura.rfq.common.api.ApiResponse;
import com.naura.rfq.security.CurrentUserHolder;
import com.naura.rfq.service.MonitorService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 系统管理员运行监控入口；权限在 Service 层以 systemAdmin 校验。 */
@RestController
@RequestMapping("/api/rfq/monitor")
@Slf4j
public class MonitorController {

    @Autowired
    private MonitorService service;

    @GetMapping("/overview")
    public ApiResponse<MonitorService.MonitorSnapshot> overview() {
        try {
            return ApiResponse.success(service.overview(CurrentUserHolder.require()));
        } catch (Exception exception) {
            log.error("Request failed in monitor overview", exception);
            throw exception;
        }
    }
}
