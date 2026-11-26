-- C01: демонстрационные пользователи для серверной проверки ролей.
-- Реальных данных нет. Пароли хранятся только как BCrypt-хеши; открытые демо-пароли описаны в README.
-- Учётные записи работают лишь при явном RTE_DEMO_USERS_ENABLED=true.

create table demo_user (
    id            bigint       primary key,
    username      varchar(64)  not null unique,
    password_hash varchar(100) not null,
    role          varchar(32)  not null,
    display_name  varchar(128) not null,
    enabled       boolean      not null default true,
    created_at    timestamptz  not null default now(),
    constraint demo_user_role_check check (role in ('INITIATOR', 'OPERATOR'))
);

comment on table demo_user is 'Демонстрационные учётные записи этапа C01 (без реальных данных)';
comment on column demo_user.role is 'Внутренний код роли: INITIATOR | OPERATOR';
comment on column demo_user.created_at is 'Момент создания, timestamptz (UTC)';

insert into demo_user (id, username, password_hash, role, display_name)
values
    (1, 'initiator', '{bcrypt}$2a$10$MvvVEKXVDD5bn77cvqTGduwyTpq/H8g6N6QcgWnBPVegugdBPW57q', 'INITIATOR', 'Демо-инициатор'),
    (2, 'operator',  '{bcrypt}$2a$10$EwEakHEmVFg9O8PV3wCkoeGYRoqY9X8l9MBhPtJheNh5UBL7LNUXe', 'OPERATOR',  'Демо-оператор');
