// SPDX-License-Identifier: MIT
// Copyright (c) 2026 WJiangzhi

package io.github.wjiangzhi.zakobakadsl.integration;

import io.github.wjiangzhi.zakobakadsl.ZakoBakAdsl;
import io.github.zct_studio.barusikozako.api.BackupIntegration;
import io.github.zct_studio.barusikozako.api.BackupService;
import io.github.zct_studio.barusikozako.api.GameContext;

/**
 * 集成入口：由宿主的 {@code barusikozako:backup_api} entrypoint / 扩展点 /
 * {@code ServiceLoader} 三者之一发现，不引用任何加载器类型。
 */
public final class AdslEntrypoint implements BackupIntegration {

    public AdslEntrypoint() {
        // 宿主通过反射创建实例，必须保留 public 无参构造
    }

    @Override
    public void onBackupService(BackupService service) {
        ZakoBakAdsl.attach(service);
    }

    /**
     * 宿主在交付 {@link GameContext} 时调用。
     *
     * <p>该方法对应公共 API 中新增的 {@code BackupIntegration#onGameContext(GameContext)}
     * 默认回调；为了让本扩展在旧版 API 上也能编译，这里不写 {@code @Override}，
     * 但签名与宿主的接口方法完全一致，因此接口分发会命中本方法。
     */
    public void onGameContext(GameContext context) {
        ZakoBakAdsl.attachGameContext(context);
    }
}
