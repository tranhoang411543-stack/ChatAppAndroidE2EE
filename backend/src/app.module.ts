import { Module } from "@nestjs/common";
import { AuthController } from "./auth.controller";
import { AuthGuard, AuthService, LocalDemoSmsInbox } from "./auth.service";
import { EmailOtpOutboxWorker } from "./otp-outbox";
import { DatabaseService } from "./database";
import { ProfileController, ProfileService } from "./profiles";
import { FriendshipController, FriendshipService } from "./friendships";
import { ConversationController, ConversationService } from "./conversations";
import { GroupAdditionController, GroupAdditionService } from "./group-additions";
import { AttachmentController, AttachmentService } from "./attachments";
import { RealtimeService } from "./realtime";
import { PushDeliveryController, PushNotificationController, PushNotificationService } from "./push-notifications";

@Module({
  controllers: [
    AuthController,
    ProfileController,
    FriendshipController,
    ConversationController,
    GroupAdditionController,
    AttachmentController,
    PushNotificationController,
    PushDeliveryController,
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
    GroupAdditionService,
    AttachmentService,
    RealtimeService,
    PushNotificationService,
  ],
})
export class AppModule {}
