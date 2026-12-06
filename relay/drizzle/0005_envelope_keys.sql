CREATE TABLE `envelope_keys` (
	`account_id` binary(16) NOT NULL,
	`public_key` varbinary(1216) NOT NULL,
	`created_at` bigint unsigned NOT NULL,
	`signature` binary(64) NOT NULL,
	CONSTRAINT `envelope_keys_account_id` PRIMARY KEY(`account_id`)
);
--> statement-breakpoint
ALTER TABLE `envelope_keys` ADD CONSTRAINT `envelope_keys_account_id_accounts_id_fk` FOREIGN KEY (`account_id`) REFERENCES `accounts`(`id`) ON DELETE cascade ON UPDATE no action;