package sample.config;

import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.data.Database;
import io.github.b077as.summer.openapi.OpenApi;
import io.github.b077as.summer.pages.Pages;
import io.github.b077as.summer.starter.ServerModule;

/** What the application takes from Summer. */
@Use({
        ServerModule.class,
        Database.class,
        Pages.class,
        OpenApi.class
})
public class Modules { }
