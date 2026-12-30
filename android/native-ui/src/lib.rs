use serde_json::{json, Value as V};
use std::sync::OnceLock;

mod diagnostics;

const TABS: [(&str, &str, &str); 4] = [
    ("home", "Пип", "pip"),
    ("settings", "Настройки", "settings"),
    ("phone", "Телефон", "phone"),
    ("more", "Ещё", "more"),
];

const FEATURES: [(usize, &str); 6] = [
    (3, "Звук"),
    (0, "Реакция на тряску"),
    (1, "Реакция на дыхание"),
    (6, "Реакция на громкие звуки"),
    (2, "Сон экраном вниз"),
    (4, "Зарядка кормит Пипа"),
];

fn rows(v: &V) -> impl Iterator<Item = &V> {
    v.as_array().into_iter().flatten()
}

fn string<'a>(v: &'a V, fallback: &'a str) -> &'a str {
    v.as_str().filter(|s| !s.is_empty()).unwrap_or(fallback)
}

fn number(v: &V, fallback: i64) -> i64 {
    v.as_i64().unwrap_or(fallback)
}

fn flag(v: &V) -> bool {
    v.as_bool() == Some(true) || v.as_i64() == Some(1)
}

fn act(action: &str) -> V {
    json!({ "action": action })
}

fn nav(page: &str) -> V {
    json!({ "action": "navigate", "page": page })
}

fn text(value: impl Into<V>) -> V {
    json!({ "kind": "text", "label": value.into() })
}

fn button(label: impl Into<V>, event: V, enabled: bool) -> V {
    json!({ "kind": "button", "label": label.into(), "event": event, "enabled": enabled })
}

fn primary(label: &str, event: V, enabled: bool) -> V {
    let mut row = button(label, event, enabled);
    row["primary"] = json!(true);
    row
}

fn link(label: &str, description: &str, page: &str) -> V {
    json!({"kind":"link", "label":label, "description":description, "event":nav(page)})
}

fn confirm(label: &str, title: &str, description: &str, mut event: V, enabled: bool) -> V {
    event["confirm"] = json!({"title":title,"description":description,"label":label});
    button(label, event, enabled)
}

fn section(title: impl Into<V>, description: &str, items: Vec<V>) -> V {
    json!({ "kind": "section", "label": title.into(), "description": description, "items": items })
}

fn options(options: &[(impl Clone + Into<V>, &str)]) -> Vec<V> {
    options
        .iter()
        .map(|(value, label)| json!({"label": label, "value": value.clone().into()}))
        .collect()
}

fn choice(label: &str, value: V, options: Vec<V>, event: V, enabled: bool) -> V {
    json!({"kind":"choice","label":label,"value":value,"options":options,"event":event,"enabled":enabled})
}

fn input(id: &str, label: &str, value: &V, input_type: &str, enabled: bool) -> V {
    json!({"kind":"input","id":id,"label":label,"value":string(value, ""),"inputType":input_type,"enabled":enabled})
}

fn toggle(label: &str, value: bool, event: V, enabled: bool) -> V {
    json!({"kind":"toggle","label":label,"value":value,"event":event,"enabled":enabled})
}

fn field(id: &str, default: V) -> V {
    json!({"field":id,"default":default})
}

fn home(s: &V) -> Vec<V> {
    let connected = flag(&s["linked"]);
    let busy = flashing(s);
    let battery = number(&s["telemetry"]["bat"], -1);
    let battery = if battery >= 0 {
        format!(
            "{battery}%{}",
            if flag(&s["telemetry"]["ch"]) {
                " · зарядка"
            } else {
                ""
            }
        )
    } else {
        "—".into()
    };
    let mood = string(&s["telemetry"]["m"], "");
    let face = rows(&guide_data()["moods"])
        .flat_map(|group| rows(&group[1]))
        .find(|entry| entry[0] == mood);
    let pose = face.map_or("happy", |entry| string(&entry[0], "happy"));
    let mood_label = face.map_or(mood, |entry| string(&entry[1], mood));
    let mut buttons = vec![];
    if flag(&s["paired"]) || connected {
        buttons.push(button("Отключить", act("disconnect"), !busy));
    }
    if let Some(version) = s["previousFirmware"].as_str() {
        buttons.push(button(
            format!("Откатить прошивку до {version}"),
            act("rollback"),
            connected && flag(&s["phoneReady"]) && !busy && !pending(s),
        ));
    }
    if !connected {
        let scanning = flag(&s["scanning"]);
        buttons.push(primary(
            if scanning {
                "Поиск Пипа…"
            } else {
                "Найти Пипа"
            },
            act("scan"),
            !scanning,
        ));
        buttons.extend(rows(&s["devices"]).filter_map(V::as_str).map(|address| {
            button(
                format!(
                    "Pip · {}",
                    address
                        .get(address.len().saturating_sub(8)..)
                        .unwrap_or(address)
                ),
                json!({"action":"connect","address":address}),
                true,
            )
        }));
    }
    vec![
        json!({"kind":"hero","label":"Мой Пип","online":connected,
            "connection":string(&s["connection"], if connected { "Подключён по Bluetooth" } else { "Брелок не подключён" }),
            "image":pose, "mood":mood_label,
            "metrics":[["Заряд",battery],["Прошивка",string(&s["config"]["ver"], "—")]]}),
        section("Подключение", "", buttons),
        section(
            "На брелоке",
            "",
            vec![
                link("Игры", "Запустить игру на Пипе", "games"),
                link(
                    "Экран и питание",
                    "Яркость, оформление и время сна",
                    "display",
                ),
            ],
        ),
    ]
}

fn flashing(s: &V) -> bool {
    matches!(s["progress"].as_i64(), Some(0..=99))
}

fn pending(s: &V) -> bool {
    flag(&s["savingSettings"]) || flashing(s)
}

fn settings(s: &V) -> Vec<V> {
    vec![
        section(
            "Брелок",
            "",
            vec![
                link(
                    "Экран и питание",
                    "Яркость, оформление и время сна",
                    "display",
                ),
                link(
                    "Звук и реакции",
                    "Звук, жесты и реакции на окружающее",
                    "reactions",
                ),
                link(
                    "Профиль и Quick QR",
                    "Именной бейдж и четыре ссылки",
                    "profile",
                ),
            ],
        ),
        section(
            "Приложение",
            "",
            vec![choice(
                "Тема приложения",
                s["appTheme"].clone(),
                options(&[
                    ("system", "Системная"),
                    ("light", "Светлая"),
                    ("dark", "Тёмная"),
                ]),
                json!({"action":"theme","key":"mode"}),
                true,
            )],
        ),
    ]
}

fn display(s: &V) -> Vec<V> {
    let c = &s["config"];
    let enabled = !pending(s);
    let brightness = json!(number(&c["bright"], 80).clamp(10, 100));
    let theme = json!(number(&c["theme"], 1));
    vec![
        section(
            "Экран",
            "",
            vec![
                choice(
                    "Оформление экрана",
                    theme.clone(),
                    options(&[(1, "Приборка"), (3, "Диагностика")]),
                    json!({"action":"draft","id":"theme"}),
                    enabled,
                ),
                json!({"kind":"slider","id":"bright","label":"Яркость","value":brightness,
                "min":10,"max":100,"steps":89,"unit":"%","enabled":enabled}),
                primary(
                    "Сохранить экран",
                    json!({"action":"display","bright":field("bright", brightness),"theme":field("theme", theme)}),
                    enabled,
                ),
            ],
        ),
        section(
            "Питание",
            if flag(&c["maxsave"]) {
                "Максимальная экономия ограничивает яркость до 25% и время до сна до 10 секунд. Во сне отключаются Bluetooth и шагомер. Для пробуждения трижды коснитесь экрана."
            } else if flag(&c["sleep"]) {
                "Пип спит. Трижды быстро коснитесь экрана брелока, чтобы его разбудить."
            } else if flag(&c["tapwake"]) {
                "Чтобы разбудить Пипа, трижды быстро коснитесь экрана брелока."
            } else {
                ""
            },
            vec![
                choice(
                    "Автоматический сон",
                    json!(number(&c["power"], 30)),
                    options(&[
                        (15, "15 секунд"),
                        (30, "30 секунд"),
                        (60, "1 минута"),
                        (120, "2 минуты"),
                        (300, "5 минут"),
                        (0, "Никогда"),
                    ]),
                    json!({"action":"power","key":"power"}),
                    enabled,
                ),
                toggle("Отключить автопробуждение", flag(&c["tapwake"]), act("tapwake"), enabled && c.get("tapwake").is_some()),
                toggle("Звук уведомлений при блокировке", flag(&c["locksound"]), act("locksound"), enabled && c.get("locksound").is_some()),
                toggle("Энергосбережение", flag(&c["eco"]), act("eco"), enabled && !flag(&c["maxsave"])),
                toggle("Максимальная экономия", flag(&c["maxsave"]), act("maxsave"), enabled && c.get("maxsave").is_some()),
            ],
        ),
    ]
}

fn reactions(s: &V) -> Vec<V> {
    let c = &s["config"]["feat"];
    let items = FEATURES.map(|(i, label)| {
        toggle(
            label,
            flag(&c[i]),
            json!({"action":"feature","index":i}),
            !pending(s),
        )
    });
    vec![
        section(
            "Динамик",
            "Звуки Пипа и щелчки при навигации по брелоку.",
            vec![items[0].clone()],
        ),
        section("Датчики и уход", "", items[1..].to_vec()),
    ]
}

fn profile(s: &V) -> Vec<V> {
    let c = &s["config"];
    let enabled = !pending(s);
    let mut sections = vec![profile_form(
        "Бейдж",
        ["Имя", "Фамилия", "Подпись"],
        [&c["first"], &c["last"], &c["org"]],
        None,
        enabled,
    )];
    for i in 0..4 {
        let row = &c["links"][i];
        sections.push(profile_form(
            &format!("Quick QR · {}", i + 1),
            ["Название", "Подпись", "Адрес"],
            [&row[0], &row[1], &row[2]],
            Some(i),
            enabled,
        ));
    }
    sections.push(section(
        "Сайт Пипа",
        "Последний QR всегда ведёт на bysquad.github.io/Pip-KeyPet/. Чтобы убрать личный код, очистите адрес и сохраните ссылку.",
        vec![],
    ));
    sections
}

fn profile_form(
    title: &str,
    labels: [&str; 3],
    values: [&V; 3],
    index: Option<usize>,
    enabled: bool,
) -> V {
    let prefix = index.map_or_else(|| "badge".into(), |i| format!("link-{i}"));
    let ids = [0, 1, 2].map(|i| format!("{prefix}-{i}"));
    let mut items: Vec<_> = (0..3)
        .map(|i| {
            input(
                &ids[i],
                labels[i],
                values[i],
                if index.is_some() && i == 2 {
                    "url"
                } else {
                    "text"
                },
                enabled,
            )
        })
        .collect();
    let values = (0..3)
        .map(|i| field(&ids[i], json!(string(values[i], ""))))
        .collect::<Vec<_>>();
    if let Some(i) = index {
        items.push(button(
            "Сохранить ссылку",
            json!({"action":"link","index":i,"values":values}),
            enabled,
        ));
    } else {
        items.push(primary(
            "Сохранить бейдж",
            json!({"action":"badge","values":values}),
            enabled,
        ));
    }
    section(title, "", items)
}

fn phone(s: &V) -> Vec<V> {
    let ready = flag(&s["phoneReady"]);
    let access = flag(&s["notificationAccess"]);
    let mut notifications = vec![button(
        "Доступ к уведомлениям",
        act("notificationAccess"),
        true,
    )];
    if s["config"].is_object() {
        notifications.push(choice(
            "Текст уведомлений на Пипе",
            json!(number(&s["config"]["privacy"], 1)),
            options(&[
                (1, "Скрывать до открытия"),
                (0, "Показывать сразу"),
                (2, "Не показывать"),
            ]),
            act("privacy"),
            !pending(s),
        ));
    }
    let recorder = number(&s["recorder"], 0).clamp(0, 3) as usize;
    vec![
        section(
            "Телефон и брелок",
            if ready {
                "Связь активна. Пип может принимать события телефона."
            } else {
                "Подключите Пипа по Bluetooth, чтобы пользоваться функциями телефона."
            },
            vec![],
        ),
        section(
            "Уведомления и звонки",
            if access {
                "Доступ к уведомлениям разрешён."
            } else {
                "Разрешите доступ для уведомлений, музыки и поддерживаемых звонков."
            },
            notifications,
        ),
        section(
            "Камера",
            "Управляйте съёмкой с брелока. Снимки появятся в галерее.",
            vec![primary("Открыть камеру", act("camera"), true)],
        ),
        section(
            "Диктофон",
            "Записи с микрофона телефона сохраняются в Music/Pip.",
            vec![
                text(["Выключен", "Готов к записи", "Идёт запись", "Ошибка записи"][recorder]),
                if recorder == 0 {
                    button("Разрешить запись с Пипа", act("armRecorder"), ready)
                } else {
                    button("Выключить диктофон", act("disarmRecorder"), true)
                },
            ],
        ),
    ]
}

fn camera(s: &V) -> Vec<V> {
    let c = &s["camera"];
    vec![section(
        "Съёмка",
        string(&c["status"], ""),
        vec![
            primary("Снять", act("capture"), flag(&c["canCapture"])),
            button("Сменить камеру", act("flipCamera"), flag(&c["canFlip"])),
            button("Закрыть камеру", act("closeCamera"), true),
        ],
    )]
}

fn more(s: &V, unlocked: bool) -> Vec<V> {
    let mut tools = vec![
        link("Обновления", "Версии приложения и прошивки", "updates"),
        link("Push от USB-шлюза", "События Пипа на телефоне", "push"),
        link("Как пользоваться", "Кнопки, уход и эмоции Пипа", "guide"),
    ];
    if unlocked {
        tools.push(link(
            "Диагностика",
            "Батарея, эмоции и регулировки",
            "diagnostics",
        ));
    }
    vec![
        section("Инструменты", "", tools),
        section(
            "О приложении",
            "",
            vec![button(
                format!("Версия приложения {}", string(&s["appVersion"], "—")),
                act("version"),
                true,
            )],
        ),
    ]
}

fn games(s: &V) -> Vec<V> {
    let enabled = flag(&s["linked"]) && !pending(s);
    [
        ("fruit", "Фруктовая рулетка", "Коснитесь экрана или встряхните Пипа. Три одинаковых фрукта запускают конфетти."),
        ("wheel", "Красное / чёрное", "Коснитесь экрана или встряхните Пипа. На колесе 19 секторов, зелёный ноль выпадает реже."),
    ].into_iter().map(|(id, name, summary)| {
        section(name, summary, vec![primary(&format!("Открыть: {name}"), json!({"action":"openGame","id":id}), enabled)])
    }).collect()
}

fn updates(s: &V) -> Vec<V> {
    let busy = flag(&s["releaseBusy"]);
    let enabled = !flashing(s) && !busy;
    let mut check = vec![primary(
        if busy {
            "Проверка…"
        } else {
            "Проверить обновления"
        },
        act("checkUpdates"),
        enabled,
    )];
    if let Some(error) = s["releaseError"].as_str() {
        check.push(text(error));
    }
    if let Some(progress) = s["progress"].as_f64() {
        check.push(json!({"kind":"progress","label":"Запись прошивки","value":progress}));
    }
    let mut result = vec![section("Проверка версий", "", check)];
    for is_app in [true, false] {
        let installed = if is_app {
            &s["appVersion"]
        } else {
            &s["config"]["ver"]
        };
        let mut releases = vec![text(format!("Установлено · {}", string(installed, "—")))];
        for release in rows(&s["releases"]) {
            let tag = string(&release["tag_name"], "");
            for asset in rows(&release["assets"]) {
                let name = string(&asset["name"], "");
                if name.ends_with(".delta") || name.ends_with(".apk") != is_app {
                    continue;
                }
                let action = if is_app {
                    "downloadUpdate"
                } else {
                    "installFirmware"
                };
                let event = json!({"action":action,"tag":tag,"asset":name});
                let install = if is_app {
                    let version = name.trim_start_matches("Pip-Android-").trim_end_matches(".apk");
                    button(format!("Скачать APK {version}"), event, enabled)
                } else {
                    confirm(
                        &format!("Установить {tag}"),
                        &format!("Установить {tag}?"),
                        "Оставьте брелок рядом и обеспечьте питание на время записи.",
                        event,
                        enabled && flag(&s["phoneReady"]) && !pending(s),
                    )
                };
                releases.push(json!({"kind":"expand","label":format!("{tag}{}", if flag(&release["prerelease"]) { " · предварительная" } else { "" }),
                    "items":[text(string(&release["body"],"Без примечаний")), install]}));
            }
        }
        result.push(section(
            if is_app {
                "Приложение"
            } else {
                "Прошивка Пипа"
            },
            "",
            releases,
        ));
    }
    result
}

fn push(s: &V) -> Vec<V> {
    let enabled = !flag(&s["pushBusy"]);
    let address = &s["pushAddress"];
    let mut controls = if flag(&s["pushEnabled"]) {
        vec![
            text("Подписка активна"),
            button("Отправить тест", act("testPush"), enabled),
            button("Выключить push", act("disablePush"), enabled),
        ]
    } else {
        vec![
            input("server", "HTTPS-адрес панели", address, "url", enabled),
            input("secret", "Ключ USB-шлюза", &V::Null, "password", enabled),
            primary(
                "Включить push",
                json!({"action":"enablePush","server":field("server",json!(string(address,""))),
                "secret":field("secret",json!("")), "required":["server","secret"]}),
                enabled,
            ),
        ]
    };
    if let Some(feedback) = s["pushFeedback"].as_str().filter(|v| !v.is_empty()) {
        controls.push(text(feedback));
    }
    vec![section(
        "USB-шлюз",
        "Низкий заряд, полная зарядка, потеря связи и завершение прошивки.",
        controls,
    )]
}

fn guide_data() -> &'static V {
    static DATA: OnceLock<V> = OnceLock::new();
    DATA.get_or_init(|| serde_json::from_str(include_str!("guide.json")).expect("valid guide data"))
}

fn guide() -> Vec<V> {
    let data = guide_data();
    let topics = rows(&data["topics"])
        .map(|topic| {
            let items: Vec<_> = rows(&topic[2])
                .flat_map(|tip| {
                    [
                        json!({"kind":"subtitle","label":tip[0]}),
                        json!({"kind":"instruction","label":tip[1]}),
                    ]
                })
                .collect();
            json!({"kind":"expand","label":topic[1],"items":items})
        })
        .collect();
    let atlas = rows(&data["moods"]).map(|group| {
        let items: Vec<_> = rows(&group[1]).map(|mood| {
            let description = rows(mood).skip(2).filter_map(V::as_str).collect::<Vec<_>>().join("\n\n");
            json!({"kind":"expand","label":mood[1],"items":[{"kind":"image","image":mood[0]}, text(description)]})
        }).collect();
        json!({"kind":"expand","label":group[0],"items":items})
    }).collect();
    vec![
        section("Брелок и телефон", "", topics),
        section("Атлас эмоций", "", atlas),
    ]
}

pub fn render(s: &V, page: &str, unlocked: bool, local: &V) -> V {
    let page = if s["camera"].is_object() {
        "camera"
    } else {
        page
    };
    let (page, title, parent, mut content) = match page {
        "settings" => (page, "Настройки", "", settings(s)),
        "phone" => (page, "Телефон", "", phone(s)),
        "more" => (page, "Ещё", "", more(s, unlocked)),
        "display" | "reactions" | "profile" => {
            let (title, build): (&str, fn(&V) -> Vec<V>) = match page {
                "display" => ("Экран и питание", display),
                "reactions" => ("Звук и реакции", reactions),
                _ => ("Профиль и Quick QR", profile),
            };
            (
                page,
                title,
                "settings",
                if s["config"].is_object() && flag(&s["linked"]) {
                    build(s)
                } else {
                    vec![section(
                        "Настройки брелока",
                        "Подключите Пипа, чтобы прочитать настройки.",
                        vec![link("К подключению", "", "home")],
                    )]
                },
            )
        }
        "games" => (page, "Игры", "home", games(s)),
        "updates" => (page, "Обновления", "more", updates(s)),
        "push" => (page, "Push от USB-шлюза", "more", push(s)),
        "guide" => (page, "Как пользоваться", "more", guide()),
        "diagnostics" if unlocked => (page, "Диагностика", "more", diagnostics::page(s, local)),
        "camera" => (page, "Камера", "phone", camera(s)),
        _ => ("home", "Pip", "", home(s)),
    };
    if flag(&s["savingSettings"]) {
        content.insert(
            0,
            json!({"kind":"progress","label":"Сохраняем настройки на Пипе"}),
        );
    }
    if let Some(message) = s["message"].as_str().filter(|m| !m.is_empty()) {
        content.insert(0, json!({"kind":"notice","label":message}));
    }
    json!({
        "page":page,"title":title,"parent":parent,"items":content,
        "tabs":TABS.map(|(page,label,icon)| json!({"page":page,"label":label,"icon":icon})),
        "theme":{
            "light":{"background":"#F9F5EC","surface":"#FFFFFF","text":"#241C19","muted":"#66564C",
                "primary":"#873C24","onPrimary":"#FFFFFF","accent":"#FFDAC7","onAccent":"#542411","outline":"#CDBCAF"},
            "dark":{"background":"#171311","surface":"#25201D","text":"#F8E9DF","muted":"#D7C2B5",
                "primary":"#FFB598","onPrimary":"#4A200F","accent":"#64351F","onAccent":"#FFE0D0","outline":"#827061"},
            "hero":"#29211E","heroText":"#FFF3E8","signal":"#BEE3AB","radius":24,"gap":14,"padding":18
        }
    })
}

fn resolve(node: &V, fields: &V) -> V {
    if let Some(id) = node["field"].as_str() {
        return fields
            .get(id)
            .cloned()
            .unwrap_or_else(|| node["default"].clone());
    }
    match node {
        V::Array(values) => V::Array(values.iter().map(|v| resolve(v, fields)).collect()),
        V::Object(values) => V::Object(
            values
                .iter()
                .map(|(k, v)| (k.clone(), resolve(v, fields)))
                .collect(),
        ),
        _ => node.clone(),
    }
}

pub fn activate(request: &V) -> V {
    let mut event = resolve(&request["event"], &request["fields"]);
    let Some(event_fields) = event.as_object_mut() else {
        return V::Null;
    };
    event_fields.remove("confirm");
    event_fields.remove("required");
    if let Some(prefix) = event_fields.remove("commandPrefix") {
        let value = request["value"].as_f64().unwrap_or_default();
        event_fields.insert(
            "command".into(),
            json!(format!("{} {value:.5}", string(&prefix, ""))),
        );
    } else if let Some(prefix) = event_fields.remove("choicePrefix") {
        let value = &request["value"];
        event_fields.insert(
            "command".into(),
            json!(format!(
                "{} {}",
                string(&prefix, ""),
                value
                    .as_str()
                    .map(str::to_owned)
                    .unwrap_or_else(|| value.to_string())
            )),
        );
    } else if event_fields.remove("demo").is_some() {
        let duration = event_fields
            .remove("seconds")
            .and_then(|v| v.as_str()?.parse::<i64>().ok())
            .unwrap_or(3)
            .clamp(1, 60);
        let selected = event_fields
            .remove("moods")
            .and_then(|v| v.as_array().cloned())
            .unwrap_or_default();
        let ids = selected
            .iter()
            .filter_map(V::as_i64)
            .map(|id| id.to_string())
            .collect::<Vec<_>>()
            .join(" ");
        event_fields.insert(
            "command".into(),
            json!(format!("demo {duration} {ids}").trim_end()),
        );
    } else if let Some(value) = request.get("value").filter(|v| !v.is_null()) {
        let key = event_fields
            .remove("key")
            .and_then(|v| v.as_str().map(str::to_owned))
            .unwrap_or_else(|| "value".into());
        event_fields.insert(key, value.clone());
    }
    event
}

#[cfg(test)]
mod tests {
    use super::*;

    fn controls(tree: &V) -> Vec<&V> {
        rows(&tree["items"])
            .flat_map(|item| std::iter::once(item).chain(controls(item)))
            .collect()
    }

    #[test]
    fn guide_links_resolve_to_visible_sections() {
        let data = guide_data();
        for tip in rows(&data["topics"]).flat_map(|topic| rows(&topic[2])) {
            for part in tip[1].as_str().unwrap().split("](").skip(1) {
                let (id, _) = part.split_once(')').unwrap();
                let target = &data["targets"][id];
                let page = target["page"].as_str().expect(id);
                let state = json!({"linked":true,"config":{}});
                let view = render(&state, page, false, &V::Null);
                assert_eq!(view["page"], page);
                assert!(rows(&view["items"]).any(|item| item["label"] == target["label"]), "{id}");
            }
        }
    }

    #[test]
    fn device_state_controls_delivery() {
        let linked = json!({"linked":true,"config":{"feat":[1,1,1,0,1,1,1]}});
        let view = render(&linked, "reactions", false, &V::Null);
        let sound = controls(&view)
            .into_iter()
            .find(|row| row["label"] == "Звук")
            .unwrap();
        assert_eq!(sound["value"], false);
        assert_eq!(
            activate(&json!({"event":sound["event"],"value":true})),
            json!({"action":"feature","index":3,"value":true})
        );

        for state in [
            json!({"linked":true,"config":{},"savingSettings":true}),
            json!({"linked":true,"config":{},"progress":23}),
        ] {
            let frame = render(&state, "reactions", false, &V::Null);
            assert!(controls(&frame)
                .iter()
                .filter(|row| row["kind"] == "toggle")
                .all(|row| row["enabled"] == false));
        }
        let offline = render(&json!({}), "profile", false, &V::Null);
        assert!(controls(&offline).iter().all(|row| row["kind"] != "input"));
    }

    #[test]
    fn lock_sound_requires_support_and_is_independent_of_wake_mode() {
        for value in [None, Some(0), Some(1)] {
            let mut cfg = json!({"tapwake":1, "eco":1});
            if let Some(v) = value {
                cfg["locksound"] = json!(v);
            }
            let frame = render(&json!({"linked":true,"config":cfg}), "display", false, &V::Null);
            let toggle = controls(&frame).into_iter()
                .find(|row| row["event"]["action"] == "locksound").unwrap();
            assert_eq!(toggle["enabled"], value.is_some());
            assert_eq!(toggle["value"], value == Some(1));
            assert_eq!(activate(&json!({"event":toggle["event"],"value":true})),
                       json!({"action":"locksound","value":true}));
        }
    }

    #[test]
    fn maximum_saving_requires_firmware_support() {
        for (cfg, supported) in [(json!({}), false), (json!({"maxsave":1,"eco":0}), true)] {
            let frame = render(&json!({"linked":true,"config":cfg}), "display", false, &V::Null);
            let toggle = controls(&frame).into_iter()
                .find(|row| row["event"]["action"] == "maxsave").unwrap();
            assert_eq!(toggle["enabled"], supported);
            assert_eq!(toggle["value"], supported);
            assert_eq!(activate(&json!({"event":toggle["event"],"value":false})),
                       json!({"action":"maxsave","value":false}));
        }
    }

    #[test]
    fn nested_fields_and_range_limits_are_preserved() {
        let command = activate(&json!({
            "event":{"action":"link","index":1,"values":[field("name",json!("")),field("description",json!("Ссылка")),field("url",json!(""))]},
            "fields":{"name":"Пип","url":"https://example.test"}
        }));
        assert_eq!(
            command,
            json!({"action":"link","index":1,"values":["Пип","Ссылка","https://example.test"]})
        );
        assert_eq!(
            activate(
                &json!({"event":{"action":"diagnostic","demo":true,"seconds":"190","moods":[1,3]}})
            ),
            json!({"action":"diagnostic","command":"demo 60 1 3"})
        );
    }

    #[test]
    fn every_diagnostic_app_has_a_command() {
        let view = render(&json!({"linked":true}), "diagnostics", true, &V::Null);
        let chooser = controls(&view)
            .into_iter()
            .find(|row| row["label"] == "Открыть на Пипе")
            .unwrap();
        let options: Vec<_> = rows(&chooser["options"]).collect();
        assert_eq!(options.len(), 21);
        for option in options {
            let action = activate(&json!({"event":chooser["event"],"value":option["value"]}));
            assert_eq!(action["action"], "diagnostic");
            assert_eq!(
                action["command"],
                format!("open {}", option["value"].as_str().unwrap())
            );
        }
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        objects::{JClass, JString},
        sys::jstring,
        JNIEnv,
    };

    #[no_mangle]
    pub extern "system" fn Java_com_keypet_pip_RustPanelEngine_process(
        mut env: JNIEnv,
        _: JClass,
        input: JString,
    ) -> jstring {
        let result = env
            .get_string(&input)
            .ok()
            .and_then(|input| serde_json::from_str::<V>(&input.to_string_lossy()).ok())
            .map(|r| match r["op"].as_str() {
                Some("guideTargets") => guide_data()["targets"].clone(),
                Some("activate") => activate(&r),
                _ => render(
                    &r["state"],
                    string(&r["page"], "home"),
                    flag(&r["unlocked"]),
                    &r["local"],
                ),
            })
            .unwrap_or(V::Null);
        env.new_string(result.to_string())
            .map_or(std::ptr::null_mut(), JString::into_raw)
    }
}
