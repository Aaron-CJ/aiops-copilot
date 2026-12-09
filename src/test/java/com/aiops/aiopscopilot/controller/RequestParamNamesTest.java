package com.aiops.aiopscopilot.controller;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 请求参数名必须显式声明，不能依赖编译器 -parameters 选项：
 * 缺失时 Spring 只能看到 arg0/arg1，?message= / ?mb= / ?seconds= 会静默绑定失败。
 */
class RequestParamNamesTest {

    @Test
    void agentOpsMessageNameIsExplicit() throws Exception {
        assertParamNames(AgentController.class, "ops", String.class).run("message");
    }

    @Test
    void diagnosisNamesAreExplicit() throws Exception {
        assertParamNames(DiagnosisController.class, "submit", String.class).run("message");
        assertParamNames(DiagnosisController.class, "get", String.class).run("taskId");
    }

    @Test
    void debugNamesAreExplicit() throws Exception {
        assertParamNames(DebugController.class, "memoryLeak", int.class).run("mb");
        assertParamNames(DebugController.class, "slowRequest", int.class).run("seconds");
        assertParamNames(DebugController.class, "cpuSpike", int.class, int.class).run("seconds", "threads");
    }

    private static ParamNames assertParamNames(Class<?> type, String method, Class<?>... parameterTypes)
            throws Exception {
        return new ParamNames(type.getMethod(method, parameterTypes));
    }

    private record ParamNames(Method method) {
        void run(String... expected) {
            Parameter[] parameters = method.getParameters();
            assertEquals(expected.length, parameters.length, method + " 参数数量");
            String[] actual = new String[parameters.length];
            for (int i = 0; i < parameters.length; i++) {
                RequestParam requestParam = parameters[i].getAnnotation(RequestParam.class);
                if (requestParam != null) {
                    actual[i] = requestParam.name();
                    continue;
                }
                PathVariable pathVariable = parameters[i].getAnnotation(PathVariable.class);
                if (pathVariable != null) {
                    actual[i] = pathVariable.value();
                    continue;
                }
                actual[i] = "";
            }
            assertArrayEquals(expected, actual, method + " 参数名");
        }
    }
}
