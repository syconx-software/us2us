CREATE TABLE `push_tokens` (
	`account_id` binary(16) NOT NULL,
	`token` varbinary(4096) NOT NULL,
	`token_hash` binary(32) NOT NULL,
	CONSTRAINT `push_tokens_account_id` PRIMARY KEY(`account_id`),
	CONSTRAINT `push_tokens_token_hash` UNIQUE(`token_hash`)
);
--> statement-breakpoint
ALTER TABLE `push_tokens` ADD CONSTRAINT `push_tokens_account_id_accounts_id_fk` FOREIGN KEY (`account_id`) REFERENCES `accounts`(`id`) ON DELETE cascade ON UPDATE no action;