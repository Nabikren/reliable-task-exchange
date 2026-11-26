-- C01: минимальная сохраняемая конфигурация эмулятора внешней системы.
-- Таблица живёт только в БД эмулятора; backend к ней доступа не имеет.
-- Режимы сбоев и бизнес-ответы здесь намеренно не задаются — это отдельная задача.

create table emulator_setting (
    setting_key   varchar(64)  primary key,
    setting_value varchar(256) not null,
    description   varchar(512),
    updated_at    timestamptz  not null default now()
);

comment on table emulator_setting is 'Конфигурация эмулятора (ключ — значение)';
comment on column emulator_setting.updated_at is 'Момент изменения, timestamptz (UTC)';

insert into emulator_setting (setting_key, setting_value, description)
values ('instance.label', 'local-emulator', 'Метка экземпляра эмулятора для диагностики');
