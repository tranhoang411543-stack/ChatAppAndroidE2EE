import { Module } from "@nestjs/common";
import { AuthController } from "./auth.controller";
import { AuthGuard, AuthService, LocalDemoSmsInbox } from "./auth.service";
import { EmailOtpOutboxWorker } from "./otp-outbox";
import { DatabaseService } from "./database";
import { ProfileController, ProfileService } from "./profiles";
import { FriendshipController, FriendshipService } from "./friendships";
import { ConversationController, ConversationService } from "./conversations";
import { AttachmentController, AttachmentService } from "./attachments";
import { RealtimeService } from "./realtime";

@Module({
  controllers: [
    AuthController,
    ProfileController,
    FriendshipController,
    ConversationController,
    AttachmentController,
  ],
  providers: [
    DatabaseService,
    AuthService,
    AuthGuard,
    LocalDemoSmsInbox,
    EmailOtpOutboxWorker,
    ProfileService,
    FriendshipService,
    ConversationService,
    AttachmentService,
    RealtimeService,
  ],
})
export class AppModule {}
