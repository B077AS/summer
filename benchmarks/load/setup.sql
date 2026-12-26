create table greetings (id bigint primary key, message text not null);
insert into greetings select n, 'greeting number ' || n from generate_series(1, 10000) n;
analyze greetings;
